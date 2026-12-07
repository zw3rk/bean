/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.network.protocols.leios.demo;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveRunner;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.relay.DiffusionTimeouts;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * A <b>notify-only</b> LeiosNotify (mux 18) intake link: one connection per ring peer whose only
 * job is to hear what that peer offers, and to write it into the shared {@link LeiosOfferBook}.
 *
 * <p><b>Why this exists — bean's offer intake had in-degree ONE.</b> Offers reached bean at exactly
 * one place: the single standing {@code leios-eb-fetch} connection ({@code
 * LeiosEbFollower.followIntoImpl}). Offers arriving there are acted on correctly, but twelve of the
 * thirteen configured ring peers could hold an EB, offer it to THEIR subscribers, and bean would
 * never hear — so the closure ladder had almost no offer information to use and dialled a rotating
 * window of the ring blind. A conformant Haskell node runs the LeiosNotify client against EVERY
 * upstream peer; bean ran it against one. This class closes that gap at the cheapest possible
 * price: a socket and two virtual threads per peer, carrying ~60-byte offers.
 *
 * <p><b>Notify-only, deliberately.</b> This loop never fetches and never serves. It negotiates
 * {@code initiatorOnly=true} and answers an offer with nothing at all — the acquisition decision
 * stays with the one owner of the schedule, {@link LeiosClosurePuller}, which reacts to the book (a
 * directed dial) or to its own rungs. Thirteen links that each fetched on offer would be thirteen
 * copies of every EB.
 *
 * <p><b>Lent for closure pulls (rc-2026w44).</b> With {@link LeiosFetchLinks} armed (the default,
 * {@code -Dcardano.bean.leios.closure.reuseLinks}), each connection registers its LeiosFetch
 * channel (mux 19) there, and the puller's pull for a closure THIS peer offered runs on it instead
 * of a fresh dial: a connection kept alive for hours is past upstream's 887 s stranger lock, a
 * fresh one never is. The puller still decides every fetch; this loop still never makes one.
 *
 * <p><b>Votes pass through a dedup gate, and that is not optional.</b> The same network vote
 * arrives on every intake link. {@link LeiosRelayStore#putVotes} re-broadcasts each batch to every
 * downstream subscriber and re-enters it into the producer's tally, so an ungated deposit would
 * republish each vote once per link. {@link LeiosVoteDedupGate} filters element-wise before the
 * deposit; see its class doc.
 *
 * <p>Announcements are ignored in this first cut. {@code LeiosProducerService.onRbAnnouncement} is
 * idempotent, so forwarding them later is safe, but header-derived registration already runs
 * ({@code -Dcardano.bean.leios.announce.fromHeader}) and N-fold idempotent calls buy nothing today.
 *
 * <p>An intake that goes quiet only narrows the offer horizon — it can never wedge anything — so
 * the supervision is deliberately simple: the same half-quiet watchdog and reconnect backoff the
 * standing link uses, and NO rotation. Each intake IS its ring slot; rotating one onto another
 * slot's peer would just duplicate a subscription and abandon a vantage point.
 */
public final class LeiosOfferIntake {

  private static final System.Logger LOG = System.getLogger(LeiosOfferIntake.class.getName());

  private LeiosOfferIntake() {}

  /**
   * Master arm for multi-peer offer intake (default {@code false} = today's exact behaviour: no
   * extra socket, no offer book, no vote gate, and the announcement defer stays at 0).
   *
   * <p>Rollback: unset the property (or set it to anything but {@code true}) and restart. No
   * rebuild, no state — the book and the gate live in memory on the intake threads.
   */
  public static final String INTAKE_PROPERTY = "cardano.bean.leios.offer.intake";

  private static final int CONNECT_TIMEOUT_MILLIS = DiffusionTimeouts.CONNECT_TIMEOUT_MILLIS;
  /**
   * CN129: the first KeepAlive cookie of a connection, uniform over word16 like the reference
   * ({@code keepAliveClient} draws every cookie, including the first, at random). A constant
   * cookie was a fingerprint shared by every connection of this node.
   */
  static int firstKeepAliveCookie() {
    return java.util.concurrent.ThreadLocalRandom.current().nextInt(0x10000);
  }

  private static final long KEEP_ALIVE_PERIOD_MILLIS = 15_000;

  /** Notifications drained per {@link #drain} batch before the loop re-arms. */
  private static final int NOTIFICATIONS_PER_BATCH = 256;

  /**
   * Application-level inactivity deadline, mirroring the standing link's watchdog: {@code
   * MuxChannel.receiveItem}'s wait is untimed and uninterruptible, so closing the mux is the only
   * way out of a half-quiet peer (keepalive answered, stream silent). Two minutes is unambiguous on
   * a net that carries an announcement roughly every 20 s.
   */
  private static final long INACTIVITY_MILLIS = 120_000;

  private static final long RECONNECT_BACKOFF_MILLIS = 5_000;

  /** What one intake batch heard (tests/ops). */
  public record Stats(int bodyOffers, int closureOffers, int votesAdmitted, int announcements) {}

  /** The reconnect loop's constants, bundled so a test can run sub-second deadlines. */
  record Tuning(long inactivityMillis, long reconnectBackoffMillis) {
    static Tuning production() {
      return new Tuning(INACTIVITY_MILLIS, RECONNECT_BACKOFF_MILLIS);
    }
  }

  /**
   * Run the notify-only intake for {@code source} until {@code running} goes false: dial,
   * handshake, keepalive, then drain mux 18 into {@code book} (and the votes into {@code store}
   * through {@code voteGate}) — reconnecting with backoff on any disconnect. Blocks the calling
   * thread; run it on its own virtual thread.
   */
  public static void run(
      LeiosClosureSource source,
      LeiosRelayStore store,
      LeiosOfferBook book,
      LeiosVoteDedupGate voteGate,
      BooleanSupplier running) {
    run(source, store, book, voteGate, running, Tuning.production());
  }

  /**
   * As above, speaking {@code wire}'s LeiosNotify. {@link WireGeneration#W36} is the method above.
   */
  public static void run(
      LeiosClosureSource source,
      LeiosRelayStore store,
      LeiosOfferBook book,
      LeiosVoteDedupGate voteGate,
      BooleanSupplier running,
      WireGeneration wire) {
    run(
        source,
        store,
        book,
        voteGate,
        running,
        Tuning.production(),
        productionVoteHop(),
        java.util.Objects.requireNonNull(wire, "wire"));
  }

  /** As above with explicit {@link Tuning} (test seam). */
  static void run(
      LeiosClosureSource source,
      LeiosRelayStore store,
      LeiosOfferBook book,
      LeiosVoteDedupGate voteGate,
      BooleanSupplier running,
      Tuning tuning) {
    run(source, store, book, voteGate, running, tuning, productionVoteHop());
  }

  /**
   * As above with an explicit {@link LeiosVoteTrace.Hop} — the inbound counterpart of the {@code
   * hop=serve} probe.
   *
   * <p>Each intake link is its own route, and each gets its own {@code link=} label (this
   * connection's {@code Mux.peerLabel()}), so a {@code serve}/{@code recv} join on {@code (rb,
   * seat)} times our own vote's round trip <b>per peer</b> instead of averaging thirteen peers into
   * one number.
   */
  static void run(
      LeiosClosureSource source,
      LeiosRelayStore store,
      LeiosOfferBook book,
      LeiosVoteDedupGate voteGate,
      BooleanSupplier running,
      Tuning tuning,
      LeiosVoteTrace.Hop voteHop) {
    run(source, store, book, voteGate, running, tuning, voteHop, WireGeneration.W36);
  }

  /**
   * As {@link #run(LeiosClosureSource, LeiosRelayStore, LeiosOfferBook, LeiosVoteDedupGate,
   * BooleanSupplier, WireGeneration)}, additionally lending each connection's LeiosFetch channel to
   * {@code links} for closure pulls ({@link LeiosFetchLinks}); {@code null} is the method above.
   */
  public static void run(
      LeiosClosureSource source,
      LeiosRelayStore store,
      LeiosOfferBook book,
      LeiosVoteDedupGate voteGate,
      BooleanSupplier running,
      WireGeneration wire,
      LeiosFetchLinks links) {
    run(
        source,
        store,
        book,
        voteGate,
        running,
        Tuning.production(),
        productionVoteHop(),
        java.util.Objects.requireNonNull(wire, "wire"),
        links);
  }

  /**
   * As above, speaking {@code wire}'s LeiosNotify ({@link LeiosNotifyConsumer}). Under {@link
   * WireGeneration#W41} a stopped intake ends the protocol with {@code MsgQuit} → {@code MsgDone}
   * before it closes the bearer.
   */
  static void run(
      LeiosClosureSource source,
      LeiosRelayStore store,
      LeiosOfferBook book,
      LeiosVoteDedupGate voteGate,
      BooleanSupplier running,
      Tuning tuning,
      LeiosVoteTrace.Hop voteHop,
      WireGeneration wire) {
    run(source, store, book, voteGate, running, tuning, voteHop, wire, null);
  }

  /**
   * The implementation. With {@code links} non-null, each accepted connection registers its
   * LeiosFetch channel there for its whole life and unregisters it when it ends; this loop itself
   * still never fetches.
   */
  static void run(
      LeiosClosureSource source,
      LeiosRelayStore store,
      LeiosOfferBook book,
      LeiosVoteDedupGate voteGate,
      BooleanSupplier running,
      Tuning tuning,
      LeiosVoteTrace.Hop voteHop,
      WireGeneration wire,
      LeiosFetchLinks links) {
    String peerLabel = source.host() + ":" + source.port();
    while (running.getAsBoolean()) {
      LeiosEbFollower.NotifyActivity activity = new LeiosEbFollower.NotifyActivity(peerLabel);
      LeiosFetchLinks.Link link = null;
      LeiosNotifyWindow window = null;
      try (Mux mux = Mux.connectTcp(source.host(), source.port(), CONNECT_TIMEOUT_MILLIS)) {
        // initiatorOnly=true: this link never serves. It exists to HEAR offers, and adding a
        // responder bundle to thirteen links would mean thirteen store subscriptions to leak.
        HandshakeResult hs =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), source.magic());
        if (hs instanceof HandshakeResult.Accepted) {
          // This connection's request window, once it is established (a failed dial or a refused
          // handshake is not a connection): a reconnect starts a new one at zero outstanding.
          window = LeiosNotifyWindow.forConnection("intake", peerLabel);
          KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
          final int firstCookie = firstKeepAliveCookie();
          keepAlive.probe(firstCookie);
          Thread.ofVirtual()
              .name("leios-offer-intake-keepalive-" + peerLabel)
              // WS78: per-connection — an Error ends this intake connection; the loop redials.
              .uncaughtExceptionHandler(
                  PeerThreadFailures.endsConnection("leios-offer-intake-keepalive", mux))
              .start(
                  () ->
                      KeepAliveRunner.runPeriodic(
                          keepAlive,
                          firstCookie,
                          KEEP_ALIVE_PERIOD_MILLIS,
                          running,
                          mux::close));
          startInactivityWatchdog(mux, activity, running, tuning, peerLabel);
          if (links != null) {
            // The connection's age counts from the dial: that is when upstream's 887 s
            // stranger lock started (mkEgressRule t0).
            link =
                links.register(
                    source, mux.channel(DemoLeiosFetch.MINI_PROTOCOL_ID), activity.createdNanos);
          }
          MuxChannel notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
          // Once per dial, never per vote; unarmed this rebinds to Hop.OFF itself.
          LeiosVoteTrace.Hop connectionHop = voteHop.on(mux.peerLabel());
          // Once per dial too: the offer rules are per connection and span the batches below.
          LeiosOfferDiscipline.Receiver offers =
              new LeiosOfferDiscipline.Receiver(LeiosOfferDiscipline.ORIGIN);
          while (running.getAsBoolean()) {
            drain(
                notify,
                source,
                store,
                book,
                voteGate,
                NOTIFICATIONS_PER_BATCH,
                activity,
                connectionHop,
                wire,
                offers,
                window);
          }
          window.quit(notify, wire);
        }
      } catch (RuntimeException disconnected) {
        // connection ended (MuxException is a RuntimeException) — back off and redial. An intake
        // that is down costs offer breadth, never correctness: the ladder's blind fallback and the
        // other twelve intakes are still there.
      } finally {
        if (window != null) {
          window.close();
        }
        if (links != null) {
          links.unregister(link); // the next connection starts a new link, and a new lock
        }
      }
      if (running.getAsBoolean()) {
        try {
          Thread.sleep(tuning.reconnectBackoffMillis());
        } catch (InterruptedException stopped) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }
  }

  /**
   * The exact {@code hop=recv} probe production uses on an intake link: armed from {@code
   * -Dcardano.bean.leios.vote.trace.seats} alone, sinking to this class's log.
   *
   * <p>Read here for the same reason {@link DemoLeiosNotifyServer} reads it in its constructor, and
   * named for the same reason: a probe plumbed through but never armed at the call site looks
   * deployed and measures nothing.
   */
  static LeiosVoteTrace.Hop productionVoteHop() {
    return LeiosVoteTrace.Hop.recv(line -> LOG.log(System.Logger.Level.INFO, line));
  }

  /**
   * Drain up to {@code maxNotifications} notifications from ONE peer, recording every offer against
   * {@code source} and depositing only the votes the gate admits. Fetches nothing.
   */
  public static Stats drain(
      MuxChannel notify,
      LeiosClosureSource source,
      LeiosRelayStore store,
      LeiosOfferBook book,
      LeiosVoteDedupGate voteGate,
      int maxNotifications,
      LeiosEbFollower.NotifyActivity activity) {
    return drain(
        notify, source, store, book, voteGate, maxNotifications, activity, LeiosVoteTrace.Hop.OFF);
  }

  /**
   * As above, stamping {@code hop=recv} for every vote heard on this link ({@link
   * LeiosVoteTrace.Hop}). {@link LeiosVoteTrace.Hop#OFF} — the default of the overload above —
   * emits nothing.
   */
  public static Stats drain(
      MuxChannel notify,
      LeiosClosureSource source,
      LeiosRelayStore store,
      LeiosOfferBook book,
      LeiosVoteDedupGate voteGate,
      int maxNotifications,
      LeiosEbFollower.NotifyActivity activity,
      LeiosVoteTrace.Hop voteHop) {
    return drain(
        notify,
        source,
        store,
        book,
        voteGate,
        maxNotifications,
        activity,
        voteHop,
        WireGeneration.W36);
  }

  /**
   * As above, reading {@code wire}'s LeiosNotify ({@link LeiosNotifyConsumer#reply}): under {@link
   * WireGeneration#W41} a {@code MsgDone} without our {@code MsgQuit}, or a {@code MsgCanceled}
   * before it, throws. A batch never ends the protocol; {@link #run} does. The W41 offer rules see
   * only this batch here; a caller that drains one connection in several batches passes that
   * connection's {@link LeiosOfferDiscipline.Receiver} to the overload below, as {@link #run} does.
   */
  public static Stats drain(
      MuxChannel notify,
      LeiosClosureSource source,
      LeiosRelayStore store,
      LeiosOfferBook book,
      LeiosVoteDedupGate voteGate,
      int maxNotifications,
      LeiosEbFollower.NotifyActivity activity,
      LeiosVoteTrace.Hop voteHop,
      WireGeneration wire) {
    return drain(
        notify,
        source,
        store,
        book,
        voteGate,
        maxNotifications,
        activity,
        voteHop,
        wire,
        new LeiosOfferDiscipline.Receiver(LeiosOfferDiscipline.ORIGIN));
  }

  /**
   * As above, holding a W41 producer's offers to the offer discipline through {@code offers}, the
   * connection's state ({@link LeiosNotifyConsumer#reply(byte[], WireGeneration,
   * LeiosOfferDiscipline.Receiver)}): an offer that breaks it throws before it reaches the book.
   */
  public static Stats drain(
      MuxChannel notify,
      LeiosClosureSource source,
      LeiosRelayStore store,
      LeiosOfferBook book,
      LeiosVoteDedupGate voteGate,
      int maxNotifications,
      LeiosEbFollower.NotifyActivity activity,
      LeiosVoteTrace.Hop voteHop,
      WireGeneration wire,
      LeiosOfferDiscipline.Receiver offers) {
    return drain(
        notify,
        source,
        store,
        book,
        voteGate,
        maxNotifications,
        activity,
        voteHop,
        wire,
        offers,
        LeiosNotifyWindow.single());
  }

  /**
   * As above on a pipelined connection: {@code window} is the connection's request window ({@link
   * LeiosNotifyWindow}), and it spans the batches — the requests it holds outstanding at the end of
   * one batch are answered in the next. {@link LeiosNotifyWindow#single()} is the overload above.
   */
  static Stats drain(
      MuxChannel notify,
      LeiosClosureSource source,
      LeiosRelayStore store,
      LeiosOfferBook book,
      LeiosVoteDedupGate voteGate,
      int maxNotifications,
      LeiosEbFollower.NotifyActivity activity,
      LeiosVoteTrace.Hop voteHop,
      WireGeneration wire,
      LeiosOfferDiscipline.Receiver offers,
      LeiosNotifyWindow window) {
    int bodyOffers = 0;
    int closureOffers = 0;
    int votesAdmitted = 0;
    int announcements = 0;
    for (int i = 0; i < maxNotifications; i++) {
      byte[] item = window.receive(notify, wire);
      if (activity != null) {
        activity.lastNanos.set(System.nanoTime());
      }
      // The seen flag is claimed before decoding, as before the diagnostics existed: a first
      // item that fails to decode must still count as seen. Only the KIND line waits for the
      // decode; the disarmed legacy line keeps its old position.
      boolean first = activity != null && activity.seen.compareAndSet(false, true);
      boolean armed = LeiosNotifyDiag.enabled();
      if (first && !armed && activity != null) {
        LOG.log(
            System.Logger.Level.INFO,
            LeiosNotifyDiag.legacyFirstNotificationLine("intake", activity.peerLabel));
      }
      DemoLeiosNotify message = LeiosNotifyConsumer.reply(item, wire, offers);
      if (first && armed && activity != null) {
        // Decoded first so the armed diagnostic names the KIND (and, for an announcement,
        // why no fetch started).
        LOG.log(
            System.Logger.Level.INFO,
            LeiosNotifyDiag.firstNotificationLine(
                "intake",
                activity.peerLabel,
                message,
                LeiosNotifyDiag.intakeFetchNote(message)));
      }
      window.observe(message);
      switch (message) {
        case DemoLeiosNotify.BlockOffer offer -> {
          // NO FETCH. The peer holds the body; that fact is the whole payload of this link.
          book.recordBody(offer.point(), source);
          bodyOffers++;
        }
        case DemoLeiosNotify.BlockTxsOffer txOffer -> {
          // The peer's completeness signal — recording it fires the book's listener, which is what
          // turns this into an immediate directed dial at the peer that just volunteered.
          book.recordClosure(txOffer.point(), source);
          closureOffers++;
        }
        case DemoLeiosNotify.Votes v -> {
          // hop=recv on the WIRE batch, BEFORE the gate: the gate admits a vote on whichever of
          // the ~13 links delivers it first and drops the rest, so a post-gate probe would time
          // only the winning route and report nothing at all for the other twelve — which is
          // precisely the per-route comparison this measurement exists to make.
          voteHop.observe(v.votes());
          List<DemoLeiosNotify.Vote> admitted = voteGate.admit(v.votes());
          // An all-duplicate batch is dropped whole. `admit` returns the caller's OWN list when it
          // filtered nothing, so an unarmed gate deposits exactly what arrived, empty batch
          // included.
          if (admitted == v.votes() || !admitted.isEmpty()) {
            store.putVotes(admitted);
            votesAdmitted += admitted.size();
          }
        }
        case DemoLeiosNotify.Done ignored -> {
          // W36 only: under W41 a Done without our MsgQuit does not reach here.
          return new Stats(bodyOffers, closureOffers, votesAdmitted, announcements);
        }
        case DemoLeiosNotify.BlockAnnouncement announcement -> {
          if (wire.atLeast(WireGeneration.W41)) {
            // Offer discipline is not header authentication. The store records this hint
            // without using it as equivocation evidence.
            store.putAnnouncement(announcement);
          }
          announcements++;
        }
        default -> announcements++;
      }
    }
    return new Stats(bodyOffers, closureOffers, votesAdmitted, announcements);
  }

  /** The half-quiet watchdog: closing the mux is the only exit from an untimed receive. */
  private static void startInactivityWatchdog(
      Mux mux,
      LeiosEbFollower.NotifyActivity activity,
      BooleanSupplier running,
      Tuning tuning,
      String peerLabel) {
    long sleepMillis = Math.min(KEEP_ALIVE_PERIOD_MILLIS, tuning.inactivityMillis());
    Thread.ofVirtual()
        .name("leios-offer-intake-inactivity-" + peerLabel)
        .uncaughtExceptionHandler(
            PeerThreadFailures.endsConnection("leios-offer-intake-inactivity", mux))
        .start(
            () -> {
              long deadlineNanos = tuning.inactivityMillis() * 1_000_000L;
              try {
                while (running.getAsBoolean()) {
                  Thread.sleep(sleepMillis);
                  if (System.nanoTime() - activity.lastNanos.get() > deadlineNanos) {
                    LOG.log(
                        System.Logger.Level.WARNING,
                        "🌿 offer-intake: no notification for "
                            + tuning.inactivityMillis() / 1000
                            + "s from "
                            + peerLabel
                            + " — reconnecting (the offer horizon narrows until it returns)");
                    activity.halfQuiet.set(true);
                    mux.close();
                    return;
                  }
                }
              } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
              }
            });
  }
}
