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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveRunner;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.relay.DiffusionTimeouts;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.function.BooleanSupplier;

/**
 * The <b>EB-layer follower</b> client driver: drains {@code LeiosNotify} (mux 18) and, for each
 * offer, fetches over {@code LeiosFetch} (mux 19) and deposits the result into a {@link
 * LeiosRelayStore} — <b>verifying as it goes</b> (the EB hashes to the offered point; each tx
 * hashes to its EB reference). Reused by the runnable follower and by the relay tests; storing into
 * a {@link LeiosRelayStore} is what lets bean <em>re-serve</em> what it followed (follow → store →
 * serve).
 *
 * <p><b>Proactive closure pull (Leios-testnet respin, WP4).</b> On w27+ a peer sends {@code
 * MsgLeiosBlockTxsOffer} downstream ONLY once its own DB completed that EB's closure ({@code
 * AcquiredEbTxs}); consumers are expected to PULL missing txs via {@code MsgLeiosBlockTxsRequest}
 * (MSB-first tx bitmaps) and ingest the reply — on a degraded net where nobody completes closures
 * an offer-driven follower starves forever (eb-txs.dat stayed 0 bytes; votes cast=0). The pull
 * fetches the EB's <em>entire</em> closure (or the missing subset), in ≤{@link #MAX_REQUEST_BYTES}
 * sub-requests, hash-verifying every tx against its EB reference and re-requesting a
 * partially-answered subset up to {@link #MAX_CLOSURE_ATTEMPTS} rounds — then deposits the COMPLETE
 * closure at the same populate point ({@link LeiosRelayStore#putTxs} → the #193 persist +
 * downstream {@code BlockTxsOffer}). An EB whose closure the store already holds is skipped; an
 * unresponsive peer costs a bounded number of requests, never a wedge.
 *
 * <p><b>Where that pull runs (2026-07-17 closure-loss RCA).</b> A bare {@code BlockOffer} does NOT
 * imply the peer completed the closure — the w27+ upstream offers early ({@code missingEbTxs}) and
 * a closure request naming a tx its DB lacks hits a connection-killing {@code error} ({@code
 * LeiosDemoLogic.hs:182}), resetting the standing notify stream with it (the EB is then never
 * re-offered: ~75% of announced closures were lost). The dedicated {@link #follow} therefore hands
 * bare-offer closures to a {@link LeiosClosurePuller} — defer briefly for the peer's {@code
 * BlockTxsOffer} (its completeness signal; then the standing-link pull is safe), else a
 * front-loaded retry ladder on <em>throwaway connections</em>, so an upstream kill costs a
 * throwaway socket, never the standing link. The inline WP4 pull remains for puller-less callers
 * (loopback consumers / the chain-sync-bearer seam, where no dial-back target exists).
 *
 * <p><b>Standing-link rotation (2026-08-28 half-quiet episodes).</b> The pinned standing link can
 * itself go half-quiet for extended periods (musashi: ~50 minutes) while every other subsystem
 * stays healthy — the {@link #NOTIFY_INACTIVITY_MILLIS} watchdog reconnects, but by default always
 * to the same peer, so a wedged upstream re-wins every reconnect. {@link #NOTIFY_ROTATE_PROPERTY}
 * (default off) redials the NEXT source in the closure-source ring instead, never abandoning a peer
 * that has proven itself by delivering at least one notification.
 */
public final class LeiosEbFollower {

  private static final System.Logger LOG = System.getLogger(LeiosEbFollower.class.getName());

  private LeiosEbFollower() {}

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
  private static final long RECONNECT_BACKOFF_MILLIS = 5_000;

  /**
   * Operator override for the closure ladder's defer-then-pull wait ({@link
   * LeiosClosurePuller#DEFER_MILLIS}). Follows the {@code -Dcardano.bean.leios.*} convention (see
   * {@code LeiosClosureSourceResolver}); parsed leniently by {@link #resolveDeferMillis(String)} —
   * a missing or malformed value keeps the documented default, never throws.
   */
  public static final String CLOSURE_DEFER_MILLIS_PROPERTY =
      "cardano.bean.leios.closure.deferMillis";

  /**
   * Operator override for the closure ladder's rung offsets ({@link
   * LeiosClosurePuller#RUNG_OFFSETS_MILLIS}): a comma-separated list of millisecond offsets, parsed
   * leniently by {@link #resolveRungOffsetsMillis(String)} — each entry independently, a malformed
   * entry is skipped (mirrors {@code LeiosClosureSourceResolver#parse}), and an
   * empty/entirely-invalid list keeps the documented default.
   */
  public static final String CLOSURE_RUNGS_MILLIS_PROPERTY =
      "cardano.bean.leios.closure.rungsMillis";

  /**
   * Operator override for how many closure sources one <b>in-window</b> ladder rung dials at once
   * ({@code LeiosClosureSources.racingDialer}); default {@link #CLOSURE_RACE_WIDTH_DEFAULT}.
   *
   * <p>{@code 1} (or any malformed value below 1) restores the pre-2026-09-03 behaviour exactly:
   * the in-window rungs go back to {@code rotatingDialer}, one source per rung, no extra thread and
   * no extra socket. That is the rollback — unset or set to 1 and restart, no rebuild, no state.
   *
   * <p>Parsed leniently by {@link #resolveRaceWidth(String)}: a typo costs the override, never the
   * node.
   */
  public static final String CLOSURE_RACE_WIDTH_PROPERTY = "cardano.bean.leios.closure.raceWidth";

  /**
   * How many sources an in-window rung races by default.
   *
   * <p><b>Why 8.</b> Fetch success is monotone in time (measured magic-164: 0.3-12.8% SERVED at
   * announce+0..1 s rising to 76-91% at +2..4 s), because a peer that has not yet received the
   * announced EB answers with a body we reject as {@link ClosureFetchOutcome#EB_MISMATCH} rather
   * than with nothing. Earliness is therefore not fatal, it is merely improbable per peer — so the
   * counter to it is BREADTH at the earliest rung, not a later first dial, which the vote window
   * ({@code announce+3}) leaves no room for. Eight doubles the peers asked at announce+0, where the
   * per-peer odds are worst.
   *
   * <p>With the thirteen sources the magic-164 producer configures this exhausts the ring in two
   * rungs (8 claimed, then the 5 still free), and a third rung falls back to its one nominal
   * unclaimed dial. That is the deliberate trade: more peers asked EARLY, fewer distinct peers held
   * in reserve for a late rung. The resource ceiling is unchanged — the racer's one-dial-per-source
   * rule still caps throwaway connections at the configured source count however many EB ladders
   * overlap.
   */
  public static final int CLOSURE_RACE_WIDTH_DEFAULT = 8;

  /**
   * Application-level inactivity deadline for the standing notify stream. The keepalive detects a
   * DEAD connection (probe fails → {@code mux.close()}), but the failure measured live on musashi
   * (2026-08-22, thread {@code leios-eb-fetch} parked forever in {@code MuxChannel.receiveItem})
   * was a HALF-QUIET one: the upstream kept answering keepalive probes while sending no
   * notifications at all — the wedged-upstream state (a node stuck on missing EB bodies stops
   * offering but stays connected). {@code receiveItem}'s wait is untimed and uninterruptible, so
   * without this watchdog the whole Leios intake (w32 announcements, EB offers AND votes all ride
   * this one stream) is dead for the life of the process while every other subsystem looks healthy.
   * musashi carries an announcement roughly every 20 s, so two minutes of silence is unambiguous; a
   * reconnect re-resolves the relay DNS (8 A-records) and may land on a healthy one. A
   * false-positive reconnect costs one dial.
   */
  private static final long NOTIFY_INACTIVITY_MILLIS = 120_000;

  /**
   * Operator override (default {@code false} = today's exact behaviour): when the standing EB
   * notify connection ends half-quiet (the {@link #NOTIFY_INACTIVITY_MILLIS} watchdog fired) or
   * without ever delivering a notification, redial the NEXT source in the closure-source ring (see
   * {@link LeiosClosureSources}) instead of the same pinned peer. Musashi's magic-164 producer
   * measured ~50-minute half-quiet episodes where the watchdog reconnected to the SAME wedged
   * upstream every ~125 s (120 s detection + 5 s backoff) for the whole episode, freezing all
   * EB/vote intake; rotating onto an independent source — the same ring the closure ladder already
   * dials — turns that into ~2–2.5 minutes of dark time. A connection that delivered at least one
   * notification is always re-dialed first: rotation never abandons a healthy peer. Rollback: unset
   * the property (or set it to anything but {@code true}) and restart — no rebuild, no state to
   * clean (the ring position lives in memory only, on the follow thread).
   */
  public static final String NOTIFY_ROTATE_PROPERTY = "cardano.bean.leios.notify.rotate";

  /**
   * Operator override (default {@code false} = today's exact behaviour, bit-identical on the wire):
   * serve bean's own Leios layer — cast votes, forged EBs, and everything followed off the wire,
   * all held in the same {@link LeiosRelayStore} the standing connection already populates — back
   * to the peer this dedicated link dials, over the SAME connection.
   *
   * <p><b>Why this is needed (magic-164 measured, 2026-08-27/28).</b> bean serves Leios only to
   * peers that dial IN ({@code RelayServer}); every connection bean itself dials out — including
   * this standing EB link — negotiates {@code initiatorOnly=true} (see {@link
   * com.zw3rk.bean.network.protocols.handshake.Handshake#proposeVersions(long, int, int,
   * boolean)}), which tells the peer bean never serves, so a conformant peer never pulls from it. A
   * live thread-dump census showed the outbound producer's inbound subscriber count fall to ZERO
   * while its outbound-parked (never-subscribing) peer count climbed to 37: 180 cast votes, reached
   * nobody. There is no conformant PUSH on this wire (the LeiosNotify client role may send only
   * {@code RequestNext}/{@code Done}), so the fix is duplex: advertise {@code initiatorOnly=false}
   * on this link (below) AND run bean's own {@link DemoLeiosNotifyServer} (mux 18) / {@link
   * DemoLeiosFetchServer} (mux 19) responders on it, seeded from a FRESH {@link
   * LeiosRelayStore#notificationSource()} per connection (a subscription's cursor is
   * single-threaded and must never be reused).
   *
   * <p><b>Why this does not re-create #165.</b> The chain-syncing follow bearer must never carry
   * the demo Leios wire (the live relay withholds/resets {@code LeiosNotify} there — see {@code
   * NodeFollower.followBearerOpensDemoLeios}, pinned by {@code Regression_165_*}); THIS connection
   * is not that bearer — it already speaks nothing but handshake, keepalive, and mux 18/19 with
   * this exact relay, so there is no chain-sync traffic to interact with. Its blast radius is the
   * EB link only: a drop here is a routine, already-supervised reconnect (backoff + retry, or
   * rotation), never a stuck chain follow.
   *
   * <p><b>The subscription-leak hazard.</b> A {@link DemoLeiosNotifyServer} parked past its first
   * {@code RequestNext} is waiting in {@code Source.next()} — OFF the mux entirely — so {@code
   * mux.close()} alone does NOT release it (task #26); an un-released subscription pins the store's
   * notification log GC frontier forever. Every connection iteration therefore closes its {@link
   * UpstreamServe} (interrupt + bounded join) BEFORE the reconnect/rotation decision below, so a
   * leak can never accumulate across reconnects — see {@link UpstreamServe#close()}.
   *
   * <p>Rollback: unset the property (or set it to anything but {@code true}) and restart — the
   * handshake reverts to today's {@code initiatorOnly=true} bytes, no responder channel is ever
   * registered, and no serve thread is ever started. No rebuild, no state to clean.
   */
  public static final String SERVE_UPSTREAM_PROPERTY = "cardano.bean.leios.eb.serveUpstream";

  /** How many LeiosNotify notifications to drain per {@link #followInto} batch before re-arming. */
  private static final int NOTIFICATIONS_PER_BATCH = 256;

  /**
   * Per-request byte budget for a closure pull — the upstream {@code maxRequestBytesSize} (500 KB,
   * {@code demoLeiosFetchStaticEnv}); a bigger closure is pulled in multiple requests.
   */
  private static final long MAX_REQUEST_BYTES = 500_000;

  /**
   * Bounded retry rounds for a partially-answered closure pull: the missing subset is re-requested
   * at most this many times in total, then the EB is left incomplete (a later offer/reconnect
   * retries) — a flaky peer never wedges the connection.
   */
  private static final int MAX_CLOSURE_ATTEMPTS = 3;

  /** Result of a follow run: how much was acquired + verified. */
  public record Stats(int ebsStored, int txBatchesStored, int votesStored, int verifiedTxs) {}

  /**
   * The offer-graph attachments for a follow: the shared {@link LeiosOfferBook} that the
   * notify-only intake links ({@link LeiosOfferIntake}) write into, and the {@link
   * LeiosVoteDedupGate} that every vote deposit passes through.
   *
   * <p>{@link #off()} is the unarmed default and is byte-for-byte today's behaviour: no book means
   * the in-window wave composes exactly as before and every rung keeps its {@code LADDER_<n>}
   * label; the disabled gate returns the caller's own vote list, so {@code putVotes} sees precisely
   * what arrived.
   *
   * <p>The gate belongs on THIS link too, not only on the intake links: the standing link receives
   * the relay's echo of votes bean itself cast, and re-broadcasting those to every downstream
   * subscriber is the same amplification the intake links would cause.
   */
  public record OfferGraph(
      LeiosOfferBook book, LeiosVoteDedupGate voteGate, LeiosFetchLinks links) {
    public OfferGraph {
      voteGate = voteGate == null ? LeiosVoteDedupGate.DISABLED : voteGate;
    }

    /**
     * No long-lived fetch links: every closure pull dials fresh (the pre-rc-2026w44 behaviour, and
     * {@code -Dcardano.bean.leios.closure.reuseLinks=false}).
     */
    public OfferGraph(LeiosOfferBook book, LeiosVoteDedupGate voteGate) {
      this(book, voteGate, null);
    }

    /** The unarmed default — no book, no gate. */
    public static OfferGraph off() {
      return new OfferGraph(null, LeiosVoteDedupGate.DISABLED);
    }
  }

  /**
   * Run a <b>dedicated-connection</b> EB-layer follow loop until {@code running} goes false (or the
   * calling thread is interrupted): dial {@code host:port}, handshake ({@code magic}), keep-alive,
   * then loop {@link #followInto} into {@code store} — reconnecting with backoff on disconnect.
   * Blocks the calling thread; run it on its own (virtual) thread.
   *
   * <p><b>Why dedicated.</b> The live Leios relay withholds {@code LeiosNotify} when the same
   * connection also runs continuous chain-sync / block-fetch (see {@code testnet-wire.md}); the EB
   * layer must dial its own link, separate from the ledger follow. Extracted here from an
   * external-indexer follower so the node-app producer and that indexer share one implementation
   * (the protocol mechanics already live in {@link #followInto}).
   *
   * <p>The caller re-serves / folds what lands in {@code store} (a {@link LeiosRelayStore} fans
   * each {@code putEb}/{@code putTxs}/{@code putVotes} out to its subscribers), so this method only
   * owns the connection + run-loop.
   */
  public static void follow(
      String host, int port, long magic, LeiosRelayStore store, BooleanSupplier running) {
    follow(host, port, magic, store, running, LeiosClosurePuller.AcquisitionListener.NONE);
  }

  /**
   * As {@link #follow(String, int, long, LeiosRelayStore, BooleanSupplier)} with an acquisition
   * accounting listener (the per-EB vote ledger): every closure acquisition is attributed to its
   * path — {@code OFFER} (standing on-offer pull, reported below), {@code LADDER_n} / exhausted
   * (reported by the {@link LeiosClosurePuller} the listener is attached to). Accounting only — the
   * acquisition strategy is unchanged.
   */
  public static void follow(
      String host,
      int port,
      long magic,
      LeiosRelayStore store,
      BooleanSupplier running,
      LeiosClosurePuller.AcquisitionListener listener) {
    follow(
        host,
        port,
        magic,
        LeiosClosureSources.single(new LeiosClosureSource(host, port, magic)),
        store,
        running,
        listener);
  }

  /**
   * As above, with an explicit set of closure sources. The <b>standing</b> notify link rides {@code
   * host:port} first — that is the peer whose offers we are following — while the throwaway closure
   * ladder always rotates across {@code sources}, one per rung, regardless. Before 2026-08-26 the
   * ladder could only ever dial the standing peer, so one transient miss there was terminal (EB
   * {@code 9db9c96f625f}, cert slot 1581015: body-only fold, diverged ledger, 59 orphaned forges).
   * Since {@link #NOTIFY_ROTATE_PROPERTY} (default off), the STANDING link can walk this same ring
   * too: a reconnect that ends half-quiet or without ever delivering a notification dials the NEXT
   * source instead of retrying {@code host:port} — see {@link #shouldRotate}.
   */
  public static void follow(
      String host,
      int port,
      long magic,
      LeiosClosureSources sources,
      LeiosRelayStore store,
      BooleanSupplier running,
      LeiosClosurePuller.AcquisitionListener listener) {
    follow(
        host,
        port,
        magic,
        sources,
        store,
        running,
        listener,
        LeiosClosureSources.AttemptObserver.NONE);
  }

  /**
   * As above, additionally journaling every ladder dial's {@link ClosureFetchOutcome} to {@code
   * attemptObserver} — the same per-attempt forensics seam the targeted CertRB backstop sweep
   * already reports into ({@code LeiosClosureFetchJournal}), now covering the in-window ladder too.
   * Observability only: the dial itself is unchanged ({@link #fetchClosureOutcome}, whose {@code
   * held()} matches the old boolean {@link #fetchClosure} exactly).
   */
  public static void follow(
      String host,
      int port,
      long magic,
      LeiosClosureSources sources,
      LeiosRelayStore store,
      BooleanSupplier running,
      LeiosClosurePuller.AcquisitionListener listener,
      LeiosClosureSources.AttemptObserver attemptObserver) {
    follow(host, port, magic, sources, store, running, listener, attemptObserver, puller -> {});
  }

  /**
   * As above, additionally handing the constructed {@link LeiosClosurePuller} to {@code
   * pullerReady} exactly once — right after its listener is attached, before the reconnect loop —
   * so a caller can escalate acquisition onto THIS puller from outside the follow loop. Wired by
   * {@code FullNodeMain} to {@code LeiosProducerService.setAnnouncedClosureAcquirer}: the
   * announcement-triggered acquisition fix needs a handle to {@link LeiosClosurePuller#escalate} a
   * fresh announcement's closure, and the puller otherwise never leaves this method.
   */
  public static void follow(
      String host,
      int port,
      long magic,
      LeiosClosureSources sources,
      LeiosRelayStore store,
      BooleanSupplier running,
      LeiosClosurePuller.AcquisitionListener listener,
      LeiosClosureSources.AttemptObserver attemptObserver,
      java.util.function.Consumer<LeiosClosurePuller> pullerReady) {
    follow(
        host,
        port,
        magic,
        sources,
        store,
        running,
        listener,
        attemptObserver,
        pullerReady,
        OfferGraph.off());
  }

  /**
   * As above, attaching the offer graph ({@link OfferGraph}): the in-window wave leads with peers
   * that offered this EB, a closure offer dials that peer at once ({@link
   * LeiosClosurePuller#offerDirected}), rungs split their labels into {@code OFFERED_<n>} / {@code
   * LADDER_<n>}, and every vote deposit passes the dedup gate. {@link OfferGraph#off()} reproduces
   * the 9-arg form exactly.
   */
  public static void follow(
      String host,
      int port,
      long magic,
      LeiosClosureSources sources,
      LeiosRelayStore store,
      BooleanSupplier running,
      LeiosClosurePuller.AcquisitionListener listener,
      LeiosClosureSources.AttemptObserver attemptObserver,
      java.util.function.Consumer<LeiosClosurePuller> pullerReady,
      OfferGraph offerGraph) {
    follow(
        host,
        port,
        magic,
        sources,
        store,
        running,
        listener,
        attemptObserver,
        pullerReady,
        Tuning.production(),
        offerGraph);
  }

  /**
   * As above with an explicit {@link Tuning} (test seam) — production always calls the public forms
   * above, which supply {@link Tuning#production()}. See {@link #NOTIFY_ROTATE_PROPERTY} for what
   * {@code tuning.rotateStanding()} changes.
   */
  static void follow(
      String host,
      int port,
      long magic,
      LeiosClosureSources sources,
      LeiosRelayStore store,
      BooleanSupplier running,
      LeiosClosurePuller.AcquisitionListener listener,
      LeiosClosureSources.AttemptObserver attemptObserver,
      java.util.function.Consumer<LeiosClosurePuller> pullerReady,
      Tuning tuning) {
    follow(
        host,
        port,
        magic,
        sources,
        store,
        running,
        listener,
        attemptObserver,
        pullerReady,
        tuning,
        OfferGraph.off());
  }

  /**
   * As above, arming the inbound vote trace from {@code -Dcardano.bean.leios.vote.trace.seats}.
   *
   * <p>Every production entry point lands here, so the {@code hop=recv} probe is armed by the
   * property alone — no wiring change in {@code FullNodeMain}, and nothing to forget at a call
   * site. The 12-arg form below is the test seam that proves this delegation actually happens.
   */
  static void follow(
      String host,
      int port,
      long magic,
      LeiosClosureSources sources,
      LeiosRelayStore store,
      BooleanSupplier running,
      LeiosClosurePuller.AcquisitionListener listener,
      LeiosClosureSources.AttemptObserver attemptObserver,
      java.util.function.Consumer<LeiosClosurePuller> pullerReady,
      Tuning tuning,
      OfferGraph offerGraph) {
    follow(
        host,
        port,
        magic,
        sources,
        store,
        running,
        listener,
        attemptObserver,
        pullerReady,
        tuning,
        offerGraph,
        productionVoteHop());
  }

  /** Test seam: an explicit recv hop, still on the W36 table. */
  static void follow(
      String host,
      int port,
      long magic,
      LeiosClosureSources sources,
      LeiosRelayStore store,
      BooleanSupplier running,
      LeiosClosurePuller.AcquisitionListener listener,
      LeiosClosureSources.AttemptObserver attemptObserver,
      java.util.function.Consumer<LeiosClosurePuller> pullerReady,
      Tuning tuning,
      OfferGraph offerGraph,
      LeiosVoteTrace.Hop voteHop) {
    follow(
        host,
        port,
        magic,
        sources,
        store,
        running,
        listener,
        attemptObserver,
        pullerReady,
        tuning,
        offerGraph,
        voteHop,
        WireGeneration.W36,
        null);
  }

  /**
   * As {@link #follow(String, int, long, LeiosClosureSources, LeiosRelayStore, BooleanSupplier,
   * LeiosClosurePuller.AcquisitionListener, LeiosClosureSources.AttemptObserver,
   * java.util.function.Consumer, OfferGraph)}, speaking {@code wire}. Under {@link
   * WireGeneration#W36} {@code maxEbTxsSizeAt} is not read and the fetch bytes stay on the W36
   * table. Under a later generation it is {@code maxEndorserBlockTxsSize} at the EB's slot; a null
   * bound fetches no EB body.
   */
  public static void follow(
      String host,
      int port,
      long magic,
      LeiosClosureSources sources,
      LeiosRelayStore store,
      BooleanSupplier running,
      LeiosClosurePuller.AcquisitionListener listener,
      LeiosClosureSources.AttemptObserver attemptObserver,
      java.util.function.Consumer<LeiosClosurePuller> pullerReady,
      OfferGraph offerGraph,
      WireGeneration wire,
      java.util.function.LongUnaryOperator maxEbTxsSizeAt) {
    follow(
        host,
        port,
        magic,
        sources,
        store,
        running,
        listener,
        attemptObserver,
        pullerReady,
        Tuning.production(),
        offerGraph,
        productionVoteHop(),
        java.util.Objects.requireNonNull(wire, "wire"),
        maxEbTxsSizeAt);
  }

  /**
   * The implementation: explicit {@link Tuning}, {@link OfferGraph} AND {@link LeiosVoteTrace.Hop}.
   *
   * <p>{@code voteHop} is rebound to each connection's {@code Mux.peerLabel()} as it is dialled —
   * the same label the serve hop stamps — so a served vote and its echo back over the same route
   * carry the same {@code link=} and join without a lookup table.
   */
  static void follow(
      String host,
      int port,
      long magic,
      LeiosClosureSources sources,
      LeiosRelayStore store,
      BooleanSupplier running,
      LeiosClosurePuller.AcquisitionListener listener,
      LeiosClosureSources.AttemptObserver attemptObserver,
      java.util.function.Consumer<LeiosClosurePuller> pullerReady,
      Tuning tuning,
      OfferGraph offerGraph,
      LeiosVoteTrace.Hop voteHop,
      WireGeneration wire,
      java.util.function.LongUnaryOperator maxEbTxsSizeAt) {
    // 2026-07-17 RCA: closure pulls for bare BlockOffers are ISOLATED from this standing
    // connection — the puller dials on short-lived throwaway connections (defer-then-pull, then
    // the front-loaded ladder; see LeiosClosurePuller). Constructed OUTSIDE the reconnect loop so
    // a defer/ladder in flight survives a standing-link drop.
    //
    // rc-2026w44: every closure fetch below goes through ONE fetcher. With links armed
    // (offerGraph.links(), see LeiosFetchLinks) it uses the peer's long-lived intake link when that
    // peer offered the complete closure, so the upstream egress scheduler serves it at the tier an
    // aged connection has earned instead of a fresh connection's 887 s stranger lock; any other
    // pull, and any link pull that falls short, dials fresh exactly as before.
    LeiosClosureSources.RacingSourceFetcher closureFetcher =
        closureFetcher(store, wire, maxEbTxsSizeAt, offerGraph);
    // Salvage rungs (past the vote window) keep the cheap one-source-per-rung rotation.
    // The book rides along so offer-only also holds past the window: with nobody offering, a
    // salvage rung spends nothing instead of blind-dialling an un-offered EB (whose request
    // upstream drops with ExnLeiosUnknownBlockRequested).
    LeiosClosurePuller.Dialer salvageDialer =
        sources.rotatingDialer(
            (source, point, replyTimeoutNanos) ->
                closureFetcher.fetch(source, point, replyTimeoutNanos, connection -> {}),
            attemptObserver,
            offerGraph.book());
    // In-window rungs RACE (2026-09-03): the vote window fits only three rungs, so asking one
    // source per rung asked 3 of 12 and lost 12.3% of votable RBs to a fully-exhausted ladder.
    // A concurrent wave costs ~1 RTT instead of N x the reply bound, so breadth is affordable
    // exactly where it was previously ruled out. raceWidth=1 keeps the rotating dialer here too —
    // the documented, rebuild-free rollback.
    int raceWidth = resolveRaceWidth();
    // Hedging (LeiosClosureHedge): a racing rung without a winner adds one source per hedge
    // interval, a closure offer arriving mid-race joins it, and a standing on-offer pull that has
    // not finished within the interval starts the race beside it. hedgeMs=0 is the rollback.
    LeiosClosureHedge hedge = LeiosClosureHedge.fromProperties();
    LeiosClosurePuller.Dialer inWindowDialer =
        raceWidth > 1 && sources.size() > 1
            ? sources.racingDialer(
                closureFetcher,
                attemptObserver,
                raceWidth,
                // Offer terms lead the wave when the book is armed; null/empty = today's wave.
                offerGraph.book(),
                hedge)
            : salvageDialer;
    LOG.log(
        System.Logger.Level.INFO,
        inWindowDialer == salvageDialer
            ? "🌿 Leios closure ladder: in-window racing OFF — one source per rung across "
                + sources.size()
                + " source(s)"
            : "🌿 Leios closure ladder: in-window rungs race "
                + Math.min(raceWidth, sources.size())
                + " of "
                + sources.size()
                + " sources at once (first success wins); salvage rungs rotate one per rung");
    try (LeiosClosurePuller puller =
        new LeiosClosurePuller(
            salvageDialer,
            store,
            running,
            resolveDeferMillis(),
            resolveRungOffsetsMillis(),
            LeiosClosurePuller.MAX_CONCURRENT_PULLS,
            inWindowDialer,
            LeiosClosureHedge.inWindowReplyNanos())) {
      puller.setListener(listener);
      if (inWindowDialer != salvageDialer && hedge.enabled()) {
        // Only a racing in-window dialer hedges; the one-per-rung rollback stays exactly as it was.
        puller.armHedge(hedge);
        LOG.log(
            System.Logger.Level.INFO,
            "🌿 Leios closure hedge armed: +1 source per "
                + hedge.hedgeMillis()
                + " ms without a winner, mid-race closure offers join, in-window reply bound "
                + puller.inWindowReplyNanos() / 1_000_000L
                + " ms");
      }
      if (offerGraph.book() != null) {
        // The offer graph's two live edges, both owned by the puller so there is still exactly ONE
        // component deciding when a closure is dialled:
        //   1. a directed dialer — the same fetch every rung uses, aimed at ONE peer;
        //   2. the book, read only to split a rung's label (OFFERED_<n> vs LADDER_<n>).
        puller.armOfferGraph(
            offerGraph.book(),
            (point, source, replyTimeoutNanos) ->
                closureFetcher.fetch(source, point, replyTimeoutNanos, connection -> {}).held());
        // A closure offer becomes an immediate dial at the peer that volunteered it. The listener
        // is set HERE, on the one thread that owns a puller, so an intake link that starts earlier
        // simply records offers until the follow loop is up.
        // With hedging armed, an offer for a point whose race is live joins that race instead.
        offerGraph.book().setListener(hedge.offerListener(puller::offerDirected));
        LOG.log(
            System.Logger.Level.INFO,
            "🌿 Leios offer graph armed: waves lead with offerers, a closure offer dials that peer"
                + " directly, and rungs report OFFERED_<n> vs LADDER_<n>");
      }
      pullerReady.accept(puller);

      // The standing-connection ring: primary ({@code host:port}) first, then whatever else
      // `sources` names — the SAME ring the closure ladder already dials (LeiosClosureSources).
      // With rotation off, this is read for its size only (the single-source warning below); the
      // dial target stays the raw host/port/magic parameters every iteration, verbatim.
      java.util.List<LeiosClosureSource> ring = sources.all();
      int standingIdx = 0;
      if (tuning.rotateStanding()) {
        if (ring.size() > 1) {
          LOG.log(
              System.Logger.Level.INFO,
              "🌿 LeiosNotify: standing-connection rotation armed across "
                  + ring.size()
                  + " sources: "
                  + ring);
        } else {
          LOG.log(
              System.Logger.Level.WARNING,
              "🌿 LeiosNotify: standing-connection rotation is armed but there is only one"
                  + " closure source ("
                  + ring.getFirst()
                  + ") — nothing to rotate onto. Name a second, independent peer.");
        }
      }
      if (tuning.serveUpstream()) {
        LOG.log(
            System.Logger.Level.INFO,
            "🌿 LeiosNotify: serving our Leios layer (votes+EBs, mux 18/19) to the upstream we"
                + " dial — duplex handshake armed");
      }

      while (running.getAsBoolean()) {
        LeiosClosureSource dial =
            tuning.rotateStanding()
                ? ring.get(standingIdx)
                : new LeiosClosureSource(host, port, magic);
        // Per-connection health: seeds the rotation decision below AND the inactivity watchdog.
        NotifyActivity activity = new NotifyActivity(dial.host() + ":" + dial.port());
        try (Mux mux = Mux.connectTcp(dial.host(), dial.port(), CONNECT_TIMEOUT_MILLIS)) {
          // SERVE_UPSTREAM_PROPERTY rides the SAME handshake bit the diffusing followers use:
          // initiatorOnly=false ("I also serve") is required before any peer will ever pull our
          // votes/EBs back over this link (see the flag's Javadoc, §1.1 of the fix). Flag off
          // keeps initiatorOnly=true — today's exact proposal, byte for byte.
          HandshakeResult hs =
              HandshakeClient.negotiate(
                  mux.channel(MiniProtocolId.HANDSHAKE), dial.magic(), !tuning.serveUpstream());
          if (hs instanceof HandshakeResult.Accepted) {
            KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
            final int firstCookie = firstKeepAliveCookie();
            keepAlive.probe(firstCookie);
            Thread.ofVirtual()
                .name("leios-eb-keepalive")
                // WS78: this connection's helpers are per-connection; an Error ends it.
                .uncaughtExceptionHandler(
                    PeerThreadFailures.endsConnection("leios-eb-keepalive", mux))
                .start(
                    () ->
                        KeepAliveRunner.runPeriodic(
                            keepAlive,
                            firstCookie,
                            KEEP_ALIVE_PERIOD_MILLIS,
                            running,
                            mux::close));

            // Flag off ⇒ null: no responder channel is ever registered, no thread is ever
            // started — nothing beyond the handshake bit above differs from today.
            UpstreamServe serve =
                tuning.serveUpstream()
                    ? UpstreamServe.start(
                        mux, store, dial.host() + ":" + dial.port(), running, wire)
                    : null;
            LeiosNotifyWindow window = null;
            LeiosNotifyOfferWorker offerWorker = null;
            Thread watchdog = null;
            try {
              MuxChannel notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
              MuxChannel fetch = mux.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
              // Bind hop=recv to THIS connection. Once per dial, never per vote; unarmed it
              // rebinds to LeiosVoteTrace.Hop.OFF itself and allocates nothing.
              LeiosVoteTrace.Hop connectionHop = voteHop.on(mux.peerLabel());
              // One offer discipline for the whole connection. A fresh Receiver per 256-item
              // batch forgets the announcement that arrived at the end of the previous batch,
              // and the next batch's closure offer is ExnLeiosClosureOfferWithoutAnnouncement
              // (upstream keeps lnpsAnnouncements for the connection; 5cc95f4c
              // LeiosDemoLogic.hs:2225,2261).
              LeiosOfferDiscipline.Receiver connectionOffers =
                  new LeiosOfferDiscipline.Receiver(LeiosOfferDiscipline.ORIGIN);
              // The half-quiet-upstream watchdog (see NOTIFY_INACTIVITY_MILLIS): closing the mux
              // is the ONLY way out of receiveItem's untimed wait; the close surfaces there as a
              // MuxException, which the outer catch turns into backoff + reconnect (+ rotation).
              long watchdogSleepMillis =
                  Math.min(KEEP_ALIVE_PERIOD_MILLIS, tuning.notifyInactivityMillis());
              watchdog =
                  startInactivityWatchdog(
                      running,
                      watchdogSleepMillis,
                      tuning.notifyInactivityMillis(),
                      activity,
                      mux::close,
                      PeerThreadFailures.endsConnection("leios-eb-inactivity", mux));
              // followInto returns after a Done or the batch cap; loop it so a long-lived follow
              // keeps draining the EB layer into the store. The request window spans the batches:
              // it is this connection's, and the requests it holds outstanding stay outstanding
              // from one batch to the next.
              window = LeiosNotifyWindow.forConnection("standing", activity.peerLabel);
              if (window.depth() > 1) {
                // Pipelined: the EB-body fetch and the closure pull leave this loop, so a slow
                // fetch no longer holds back the votes queued behind its offer.
                offerWorker =
                    standingOfferWorker(puller, store, activity.peerLabel, mux, window.stats());
              }
              boolean w41 = wire.atLeast(WireGeneration.W41);
              while (running.getAsBoolean() && !activity.peerDone.get()) {
                followIntoImpl(
                    notify,
                    fetch,
                    store,
                    NOTIFICATIONS_PER_BATCH,
                    TARGETED_REPLY_TIMEOUT_NANOS,
                    puller,
                    activity,
                    offerGraph.voteGate(),
                    connectionHop,
                    wire,
                    w41 ? connectionOffers : null,
                    w41 ? maxEbTxsSizeAt : null,
                    window,
                    offerWorker);
              }
            } finally {
              // AD110: the watchdog belongs to this connection; wake it so it neither lingers
              // asleep nor reports an already-ended connection as half-quiet.
              if (watchdog != null) {
                watchdog.interrupt();
              }
              // The offer worker first: it stops taking offers and hands the queued ones to the
              // ladder, so a reconnect loses none of them.
              if (offerWorker != null) {
                offerWorker.close();
              }
              if (window != null) {
                window.close();
              }
              // The servers die with the connection: interrupt (task #26 — a notify server
              // parked in Source.next() is OFF the mux, so mux.close() alone does not release
              // it) + bounded join, BEFORE the rotation decision below runs, so no subscription
              // ever outlives its connection (see SERVE_UPSTREAM_PROPERTY's leak-hazard note).
              if (serve != null) {
                serve.close();
              }
            }
          }
          // Refused: fall through (no separate backoff+continue) — the shared rotation+backoff
          // below treats "refused, never notified" the same as any other connection that ended
          // without ever delivering a notification.
        } catch (RuntimeException disconnected) {
          // connection ended (MuxException is a RuntimeException) — fall through to
          // backoff+reconnect. WS81: a peer's body that failed its check is counted.
          countRejected(dial.host() + ":" + dial.port(), disconnected);
        }
        if (shouldRotate(tuning.rotateStanding(), activity.halfQuiet.get(), activity.seen.get())
            && ring.size() > 1) {
          int nextIdx = (standingIdx + 1) % ring.size();
          LeiosClosureSource next = ring.get(nextIdx);
          LOG.log(
              System.Logger.Level.WARNING,
              "🌿 LeiosNotify: rotating the standing EB connection off "
                  + dial
                  + " → "
                  + next
                  + " ("
                  + (activity.halfQuiet.get() ? "half-quiet" : "never notified")
                  + ")");
          standingIdx = nextIdx;
        }
        if (running.getAsBoolean()) {
          backoff(running, tuning.reconnectBackoffMillis());
        }
      }
    }
  }

  /**
   * The per-connection half-quiet watchdog (AD110): sleeps {@code sleepMillis} at a time and, when
   * no notification arrived for {@code inactivityMillis}, logs, marks the activity half-quiet and
   * runs {@code closeMux}. The caller interrupts the returned thread when the connection ends, so
   * it exits silently instead of reporting a connection that is already gone.
   */
  static Thread startInactivityWatchdog(
      java.util.function.BooleanSupplier running,
      long sleepMillis,
      long inactivityMillis,
      NotifyActivity activity,
      Runnable closeMux,
      Thread.UncaughtExceptionHandler onFailure) {
    return Thread.ofVirtual()
        .name("leios-eb-inactivity")
        .uncaughtExceptionHandler(onFailure)
        .start(
            () -> {
              long deadlineNanos = inactivityMillis * 1_000_000L;
              try {
                while (running.getAsBoolean()) {
                  Thread.sleep(sleepMillis);
                  if (System.nanoTime() - activity.lastNanos.get() > deadlineNanos) {
                    LOG.log(
                        System.Logger.Level.WARNING,
                        String.format(
                            "🌿 LeiosNotify: no notification for %ds on the standing EB"
                                + " connection — the upstream is half-quiet (keepalive"
                                + " answered, stream silent). Reconnecting.",
                            inactivityMillis / 1000));
                    activity.halfQuiet.set(true);
                    closeMux.run();
                    return;
                  }
                }
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
  }

  /**
   * The one closure fetcher a follow's puller uses: the fresh dial ({@link #fetchClosureOutcome}),
   * or, with {@link OfferGraph#links()} armed, {@link LeiosFetchLinks#fetch} in front of it.
   */
  static LeiosClosureSources.RacingSourceFetcher closureFetcher(
      LeiosRelayStore store,
      WireGeneration wire,
      java.util.function.LongUnaryOperator maxEbTxsSizeAt,
      OfferGraph offerGraph) {
    LeiosFetchLinks.FreshFetch fresh =
        (source, point, replyTimeoutNanos, connection) ->
            fetchClosureOutcome(
                source.host(),
                source.port(),
                source.magic(),
                point,
                store,
                replyTimeoutNanos,
                connection,
                wire,
                maxEbTxsSizeAt);
    LeiosFetchLinks links = offerGraph.links();
    if (links == null) {
      return fresh::fetch;
    }
    return (source, point, replyTimeoutNanos, connection) ->
        links.fetch(
            source,
            point,
            store,
            replyTimeoutNanos,
            connection,
            wire,
            maxEbTxsSizeAt,
            offerGraph.book(),
            fresh);
  }

  /**
   * The exact {@code hop=recv} probe production uses: armed from {@code
   * -Dcardano.bean.leios.vote.trace.seats}, sinking to this class's log.
   *
   * <p>Named rather than inlined so a test can assert that the property really does arm it — the
   * failure this guards is the one the serve hop already suffered: a probe plumbed all the way
   * through, looking deployed, reading a property that armed nothing.
   */
  static LeiosVoteTrace.Hop productionVoteHop() {
    return LeiosVoteTrace.Hop.recv(line -> LOG.log(System.Logger.Level.INFO, line));
  }

  private static void backoff(BooleanSupplier running, long backoffMillis) {
    try {
      Thread.sleep(backoffMillis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * The reconnect loop's tunable constants + the {@link #NOTIFY_ROTATE_PROPERTY} / {@link
   * #SERVE_UPSTREAM_PROPERTY} flags, bundled so a test can run sub-second deadlines and toggle
   * either flag without touching a live system property. {@link #production()} carries the exact
   * deployed constants, so both flags off is bit-identical to the pre-rotation, pre-serve code.
   */
  record Tuning(
      long notifyInactivityMillis,
      long reconnectBackoffMillis,
      boolean rotateStanding,
      boolean serveUpstream) {
    /**
     * Pre-existing 3-arg shape: {@code serveUpstream=false} — every call site from before this flag
     * existed keeps compiling, unchanged, against the pre-serve default.
     */
    Tuning(long notifyInactivityMillis, long reconnectBackoffMillis, boolean rotateStanding) {
      this(notifyInactivityMillis, reconnectBackoffMillis, rotateStanding, false);
    }

    static Tuning production() {
      return new Tuning(
          NOTIFY_INACTIVITY_MILLIS,
          RECONNECT_BACKOFF_MILLIS,
          Boolean.getBoolean(NOTIFY_ROTATE_PROPERTY),
          Boolean.getBoolean(SERVE_UPSTREAM_PROPERTY));
    }
  }

  /**
   * Per-connection standing-notify health: {@code lastNanos} is the existing watchdog heartbeat
   * (touched once per drained notification); {@code seen} flips true on this connection's FIRST
   * notification, ever — the "never rotate off a healthy peer" guard reads it after the connection
   * ends; {@code halfQuiet} is set by the watchdog just before it closes the mux, the only signal
   * that distinguishes "the watchdog fired" from an ordinary remote reset.
   */
  static final class NotifyActivity {
    final java.util.concurrent.atomic.AtomicLong lastNanos =
        new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
    final java.util.concurrent.atomic.AtomicBoolean seen =
        new java.util.concurrent.atomic.AtomicBoolean();
    final java.util.concurrent.atomic.AtomicBoolean halfQuiet =
        new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * The peer ended the notify stream with {@code MsgDone} (W36). The protocol is then in {@code
     * StDone}: the standing loop must end this connection, not request into it (ZD47).
     */
    final java.util.concurrent.atomic.AtomicBoolean peerDone =
        new java.util.concurrent.atomic.AtomicBoolean();

    final String peerLabel;

    /** Taken just before the dial: the connection's age for {@link ClosurePullTimers}. */
    final long createdNanos = System.nanoTime();

    NotifyActivity(String peerLabel) {
      this.peerLabel = peerLabel;
    }
  }

  /**
   * The upstream-serve half of one dedicated-EB connection (see {@link #SERVE_UPSTREAM_PROPERTY}):
   * bean's own {@link DemoLeiosNotifyServer} (mux 18) and {@link DemoLeiosFetchServer} (mux 19)
   * responders, started on the SAME mux the standing consumption already uses, so a peer that pulls
   * from a duplex-advertising dialer gets our votes/EBs back over this one connection. Registering
   * a responder channel costs nothing on the wire (a local map insert, {@code Mux.channelFor});
   * with the flag off, this class is never constructed at all.
   *
   * <p>{@link #close()} is the load-bearing half, not decoration: a {@link DemoLeiosNotifyServer}
   * parked past its first {@code RequestNext} is waiting in {@code Source.next()} — its
   * subscription's log cursor, OFF the mux entirely — so {@code mux.close()} alone does NOT wake it
   * (mirrors task #26 in {@code RelayServer}). Left unclosed, that subscription would pin the
   * {@link LeiosRelayStore} notification log's GC frontier forever, and the dedicated link
   * reconnects routinely (every ~125 s during a half-quiet episode) — one leaked subscription per
   * reconnect is unbounded heap. {@code close()} therefore always interrupts BOTH server threads
   * before joining, regardless of whether the mux already tore down (the fetch server, parked in
   * {@code channel.receiveItem()}, is released by {@code mux.close()} alone — exactly like {@code
   * RelayServer}'s inbound fetch responder — so its interrupt is a no-op there, harmless).
   */
  static final class UpstreamServe implements AutoCloseable {
    /** Bounded so a stuck peer/thread can never hang a reconnect; see the class doc. */
    private static final long JOIN_TIMEOUT_MILLIS = 1_000;

    final Thread notify;
    final Thread fetch;

    private UpstreamServe(Thread notify, Thread fetch) {
      this.notify = notify;
      this.fetch = fetch;
    }

    /**
     * Start both responders on fresh virtual threads. {@code source} is a FRESH {@link
     * LeiosRelayStore#notificationSource()} for THIS connection — a subscription's cursor is
     * single-threaded by contract and must never be reused across connections (a reused
     * subscription would let two connections race the same cursor).
     */
    static UpstreamServe start(
        Mux mux, LeiosRelayStore store, String peerLabel, BooleanSupplier running) {
      return start(mux, store, peerLabel, running, WireGeneration.W36);
    }

    /** As above, speaking {@code wire}'s LeiosNotify and LeiosFetch. */
    static UpstreamServe start(
        Mux mux,
        LeiosRelayStore store,
        String peerLabel,
        BooleanSupplier running,
        WireGeneration wire) {
      DemoLeiosNotifyServer.Source source = store.notificationSource(wire);
      Thread notify =
          Thread.ofVirtual()
              .name("leios-eb-serve-notify")
              .uncaughtExceptionHandler(
                  PeerThreadFailures.endsConnectionOnError("leios-notify-server", mux))
              .start(
                  () ->
                      new DemoLeiosNotifyServer(
                              mux.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                              source,
                              peerLabel,
                              ProtocolViolationLog.shared(),
                              wire)
                          .serve(running));
      Thread fetch =
          Thread.ofVirtual()
              .name("leios-eb-serve-fetch")
              .uncaughtExceptionHandler(
                  PeerThreadFailures.endsConnectionOnError("leios-fetch-server", mux))
              .start(
                  () ->
                      new DemoLeiosFetchServer(
                              mux.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID),
                              store,
                              peerLabel,
                              ProtocolViolationLog.shared(),
                              wire)
                          .serve(running));
      return new UpstreamServe(notify, fetch);
    }

    /**
     * Task #26: interrupt both threads, then join each with a bound — never throws, never blocks
     * past {@link #JOIN_TIMEOUT_MILLIS} per thread. Safe to call however the connection ended: a
     * thread already dead (mux torn down before this ran) joins immediately.
     */
    @Override
    public void close() {
      notify.interrupt();
      fetch.interrupt();
      join(notify);
      join(fetch);
    }

    private static void join(Thread thread) {
      try {
        thread.join(JOIN_TIMEOUT_MILLIS);
        if (thread.isAlive()) {
          LOG.log(
              System.Logger.Level.WARNING,
              "🌿 LeiosNotify: upstream-serve thread "
                  + thread.getName()
                  + " did not terminate within "
                  + JOIN_TIMEOUT_MILLIS
                  + " ms of close()");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * The standing-connection rotation decision (see {@link #NOTIFY_ROTATE_PROPERTY}): rotate the
   * ring forward iff rotation is armed AND the connection either went half-quiet or never delivered
   * a single notification. A connection that served at least one notification and then ended some
   * other way (an ordinary remote reset) is re-dialed as-is — never rotate off a healthy peer.
   */
  static boolean shouldRotate(boolean rotateEnabled, boolean halfQuiet, boolean sawNotification) {
    return rotateEnabled && (halfQuiet || !sawNotification);
  }

  /** Resolve the production puller's defer wait from the live system property. */
  static long resolveDeferMillis() {
    return resolveDeferMillis(System.getProperty(CLOSURE_DEFER_MILLIS_PROPERTY));
  }

  /**
   * The testable form: a missing value, a non-numeric value, or a negative value all keep {@link
   * LeiosClosurePuller#DEFER_MILLIS} — this feeds the production puller's construction, so a typo
   * in an operator flag must cost the override, never the node. Zero IS a legitimate override (skip
   * the defer entirely, matching {@link LeiosClosurePuller#escalate}'s own no-defer path).
   */
  static long resolveDeferMillis(String propertyValue) {
    if (propertyValue != null) {
      try {
        long parsed = Long.parseLong(propertyValue.trim());
        if (parsed >= 0) {
          return parsed;
        }
      } catch (NumberFormatException malformed) {
        // fall through to the default below
      }
    }
    return LeiosClosurePuller.DEFER_MILLIS;
  }

  /** Resolve the in-window race width from the live system property. */
  static int resolveRaceWidth() {
    return resolveRaceWidth(System.getProperty(CLOSURE_RACE_WIDTH_PROPERTY));
  }

  /**
   * The testable form: a missing, non-numeric, or below-1 value keeps {@link
   * #CLOSURE_RACE_WIDTH_DEFAULT}; {@code 1} is a legitimate override meaning "do not race at all"
   * and is returned as-is, because that is the documented rollback.
   */
  static int resolveRaceWidth(String propertyValue) {
    if (propertyValue != null) {
      try {
        int parsed = Integer.parseInt(propertyValue.trim());
        if (parsed >= 1) {
          return parsed;
        }
      } catch (NumberFormatException malformed) {
        // fall through to the default below
      }
    }
    return CLOSURE_RACE_WIDTH_DEFAULT;
  }

  /** Resolve the production puller's rung ladder from the live system property. */
  static long[] resolveRungOffsetsMillis() {
    return resolveRungOffsetsMillis(System.getProperty(CLOSURE_RUNGS_MILLIS_PROPERTY));
  }

  /**
   * The testable form: each comma-separated entry is parsed independently — a malformed or negative
   * entry is SKIPPED (mirrors {@code LeiosClosureSourceResolver#parse}'s per-item leniency), so one
   * typo costs one rung, never the override or the node. A missing property, or a value with no
   * valid entries at all, keeps {@link LeiosClosurePuller#RUNG_OFFSETS_MILLIS}.
   */
  static long[] resolveRungOffsetsMillis(String propertyValue) {
    if (propertyValue == null) {
      return LeiosClosurePuller.RUNG_OFFSETS_MILLIS.clone();
    }
    java.util.List<Long> parsed = new java.util.ArrayList<>();
    for (String part : propertyValue.split(",")) {
      String trimmed = part.trim();
      if (trimmed.isEmpty()) {
        continue;
      }
      try {
        long v = Long.parseLong(trimmed);
        if (v >= 0) {
          parsed.add(v);
        }
      } catch (NumberFormatException malformed) {
        // skip this one rung — never let one typo cost the whole override
      }
    }
    if (parsed.isEmpty()) {
      return LeiosClosurePuller.RUNG_OFFSETS_MILLIS.clone();
    }
    long[] result = new long[parsed.size()];
    for (int i = 0; i < result.length; i++) {
      result[i] = parsed.get(i);
    }
    return result;
  }

  /**
   * WP9 — a <b>targeted, on-demand closure fetch</b> for one EB: dial {@code host:port} on a
   * short-lived connection, handshake, fetch the EB body at {@code point} (hash-verified) and pull
   * its FULL tx closure ({@link #pullClosure}), depositing both at the standard populate point
   * ({@code store.putEb}/{@code putTxs} → the #193 persist + {@code txsForSlot} fold resolver) —
   * then close. Used by the certification-gated EB fold when a CertRB arrives whose parent's
   * announced closure is not held locally (a deep catch-up passes historical CertRBs long before
   * the offer-driven dedicated follow reaches them; upstream's CertRB server semantics guarantee a
   * peer serving the cert block also serves that EB). Returns {@code true} iff the closure is held
   * in {@code store} afterwards; {@code false} (never throws) on any connection/protocol/verify
   * failure — the caller retries or falls back.
   */
  public static boolean fetchClosure(
      String host, int port, long magic, DemoPoint point, LeiosRelayStore store) {
    return fetchClosure(host, port, magic, point, store, TARGETED_REPLY_TIMEOUT_NANOS);
  }

  /**
   * As above with an explicit per-reply deadline — the closure ladder's in-window rungs use a tight
   * bound so a hung dial cannot eat the next rung's slot in the vote window.
   */
  public static boolean fetchClosure(
      String host,
      int port,
      long magic,
      DemoPoint point,
      LeiosRelayStore store,
      long replyTimeoutNanos) {
    return fetchClosureOutcome(host, port, magic, point, store, replyTimeoutNanos).held();
  }

  /**
   * As {@link #fetchClosure(String, int, long, DemoPoint, LeiosRelayStore, long)} but reporting
   * <b>which way</b> the fetch went ({@link ClosureFetchOutcome}) instead of a bare boolean —
   * behaviour-identical otherwise (the boolean form delegates here). The 2026-08-30 body-only
   * concession could not be root-caused because every failure mode collapsed into {@code false};
   * the per-phase outcome is what lets the concession log separate transient connectivity, a timing
   * squeeze, and a fetch-path defect. Never throws.
   */
  public static ClosureFetchOutcome fetchClosureOutcome(
      String host,
      int port,
      long magic,
      DemoPoint point,
      LeiosRelayStore store,
      long replyTimeoutNanos) {
    return fetchClosureOutcome(
        host, port, magic, point, store, replyTimeoutNanos, connection -> {});
  }

  /**
   * As above, additionally publishing the live {@link Mux} to {@code connection} as soon as it is
   * dialled, so a caller that no longer needs this fetch can tear it down at once.
   *
   * <p>This is what makes the in-window closure race cancellable. The blocking wait here is {@code
   * MuxChannel.receiveItem(replyTimeoutNanos)}, which is uninterruptible by contract ({@code
   * MuxChannel.java:350-356} remembers and restores an interrupt; only the deadline exits it), so
   * interrupting a losing dial does not stop it — closing its mux does, surfacing as the {@code
   * MuxException} the {@code FETCH_FAILED} branch below already handles. Without this seam a
   * winning race would still leave every loser holding a socket for its full reply budget, and for
   * an unreachable peer for the whole {@code CONNECT_TIMEOUT_MILLIS}.
   *
   * <p>Closing twice is safe: the {@code try (mux)} below closes it again on the way out.
   */
  public static ClosureFetchOutcome fetchClosureOutcome(
      String host,
      int port,
      long magic,
      DemoPoint point,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      java.util.function.Consumer<AutoCloseable> connection) {
    return fetchClosureOutcome(
        host, port, magic, point, store, replyTimeoutNanos, connection, WireGeneration.W36);
  }

  /** As above, speaking {@code wire}'s LeiosFetch table. No closure bound: W36 stores the body. */
  static ClosureFetchOutcome fetchClosureOutcome(
      String host,
      int port,
      long magic,
      DemoPoint point,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      java.util.function.Consumer<AutoCloseable> connection,
      WireGeneration wire) {
    return fetchClosureOutcome(
        host, port, magic, point, store, replyTimeoutNanos, connection, wire, null);
  }

  /**
   * As above, and under a generation past W36 holding the served body to {@link #checkW41Body}
   * against {@code maxEbTxsSizeAt}. A null bound on that generation fetches nothing: the same rule
   * as the standing link. W36 ignores the bound and stores the body as it always has.
   */
  public static ClosureFetchOutcome fetchClosureOutcome(
      String host,
      int port,
      long magic,
      DemoPoint point,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      WireGeneration wire,
      java.util.function.LongUnaryOperator maxEbTxsSizeAt) {
    return fetchClosureOutcome(
        host,
        port,
        magic,
        point,
        store,
        replyTimeoutNanos,
        connection -> {},
        java.util.Objects.requireNonNull(wire, "wire"),
        maxEbTxsSizeAt);
  }

  static ClosureFetchOutcome fetchClosureOutcome(
      String host,
      int port,
      long magic,
      DemoPoint point,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      java.util.function.Consumer<AutoCloseable> connection,
      WireGeneration wire,
      java.util.function.LongUnaryOperator maxEbTxsSizeAt) {
    ClosureFetchOutcome outcome =
        dialAndFetchClosure(
            host, port, magic, point, store, replyTimeoutNanos, connection, wire, maxEbTxsSizeAt);
    ClosurePullTimers.Pull pull = ClosurePullTimers.current();
    if (pull != null) {
      pull.reported(outcome); // for an asker that only sees held/missed
    }
    return outcome;
  }

  /** The body of {@link #fetchClosureOutcome}: dial, handshake, fetch, close. Never throws. */
  private static ClosureFetchOutcome dialAndFetchClosure(
      String host,
      int port,
      long magic,
      DemoPoint point,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      java.util.function.Consumer<AutoCloseable> connection,
      WireGeneration wire,
      java.util.function.LongUnaryOperator maxEbTxsSizeAt) {
    if (store.hasTxs(point)) {
      return ClosureFetchOutcome.ALREADY_HELD; // already complete — never re-fetch
    }
    long dialStartNanos = System.nanoTime();
    Mux mux;
    try {
      mux = Mux.connectTcp(host, port, CONNECT_TIMEOUT_MILLIS);
    } catch (RuntimeException connectFailed) {
      return ClosureFetchOutcome.CONNECT_FAILED;
    }
    try (mux) {
      try {
        connection.accept(mux); // the teardown handle; a broken sink must not cost the fetch
      } catch (RuntimeException sinkBug) {
        // best effort — the dial proceeds, it just cannot be cancelled early
      }
      HandshakeResult hs;
      try {
        hs = HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), magic);
      } catch (RuntimeException handshakeFailed) {
        return ClosureFetchOutcome.HANDSHAKE_REJECTED;
      }
      if (!(hs instanceof HandshakeResult.Accepted)) {
        return ClosureFetchOutcome.HANDSHAKE_REJECTED;
      }
      ClosurePullTimers.Pull pull = ClosurePullTimers.current();
      if (pull != null) {
        // A fresh connection's age at its first request is its dial + handshake time.
        long setupNanos = System.nanoTime() - dialStartNanos;
        pull.connection(ClosurePullTimers.Conn.FRESH, setupNanos / 1_000_000L, setupNanos);
      }
      return fetchClosureOnChannel(
          mux.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
          host + ":" + port,
          point,
          store,
          replyTimeoutNanos,
          wire,
          maxEbTxsSizeAt,
          null);
    } catch (RuntimeException failed) {
      countRejected(host + ":" + port, failed); // WS81: a body that failed its check, counted
      return failed instanceof ClosureCommitment.Mismatch
          ? ClosureFetchOutcome.COMMITMENT_MISMATCH // BF-3: named, the next source is tried
          : ClosureFetchOutcome.FETCH_FAILED; // protocol failure mid-fetch — never wedge
    }
  }

  /**
   * One closure fetch over an already-open LeiosFetch channel: the EB body (unless the store holds
   * it), its hash and size checks, then the full closure pull. The fresh dial ({@link
   * #fetchClosureOutcome}) and a reused intake link ({@link LeiosFetchLinks}) both run exactly
   * this, so a reused connection verifies a closure the same way a fresh one does.
   *
   * <p>{@code control} (nullable) lets the caller stop between requests and learn whether a request
   * was left unanswered; the fresh dial passes {@code null}, because it closes the connection
   * afterwards. A body that fails its check throws {@link EbBodyRejected}; the caller ends the
   * connection, as WS81 requires.
   */
  static ClosureFetchOutcome fetchClosureOnChannel(
      MuxChannel fetch,
      String peerLabel,
      DemoPoint point,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      WireGeneration wire,
      java.util.function.LongUnaryOperator maxEbTxsSizeAt,
      PullControl control) {
    ClosurePullTimers.Pull pull = ClosurePullTimers.current();
    java.util.Optional<DemoLeiosFetch.Block> stored = store.block(point);
    // BF-5: a body that came off the wire keeps its copy until it is stored (or this attempt ends).
    try (BodyReply body =
        stored.isPresent()
            ? BodyReply.held(stored.get())
            : fetchBody(fetch, point, replyTimeoutNanos, wire, control, store)) {
      if (body.deferred()) {
        // BF-5: admission sent nothing (another copy of this body is in flight and not stalled,
        // or the byte budget stayed full). Not the peer's fault, and not a miss to retry on a
        // fresh dial.
        return ClosureFetchOutcome.ADMISSION_DEFERRED;
      }
      return checkBodyThenPull(
          fetch,
          peerLabel,
          point,
          body.block(),
          store,
          replyTimeoutNanos,
          wire,
          maxEbTxsSizeAt,
          control,
          pull);
    }
  }

  /** {@link #fetchClosureOnChannel} once the body request is answered ({@code eb} null: none). */
  private static ClosureFetchOutcome checkBodyThenPull(
      MuxChannel fetch,
      String peerLabel,
      DemoPoint point,
      DemoLeiosFetch.Block eb,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      WireGeneration wire,
      java.util.function.LongUnaryOperator maxEbTxsSizeAt,
      PullControl control,
      ClosurePullTimers.Pull pull) {
    if (eb == null) {
      // #126 skip semantics: a bean peer missing the body sends NOTHING — indistinguishable on the
      // wire from an unresponsive peer, so the outcome says both. (A Haskell peer drops the
      // connection instead: ExnLeiosUnknownBlockRequested, LeiosDemoLogic.hs:279 at 840e789b.)
      return ClosureFetchOutcome.NO_EB_REPLY;
    }
    byte[] served = ebHashOf(point, eb);
    if (!Arrays.equals(served, point.ebHash()) && eb.references().isEmpty()) {
      // The prototype answers "I don't hold this EB" with an EMPTY body rather than with silence
      // (see ClosureFetchOutcome.EB_ABSENT). An EB that really were empty would hash to what we
      // asked for and never reach here, so an empty body under a non-matching hash is always the
      // sentinel. It is a routine negative, not a corrupt peer: the caller keeps the source.
      return ClosureFetchOutcome.EB_ABSENT;
    }
    if (!Arrays.equals(served, point.ebHash())) {
      // A NON-EMPTY body under the wrong hash is genuinely anomalous — the routine "not yet"
      // negative is EB_ABSENT above. Keep the full record: a served hash stable across peers
      // means they agree on some other EB for this slot, one that differs per peer means each
      // served its own, and either would be a protocol finding rather than a timing one.
      LOG.log(
          System.Logger.Level.INFO,
          () ->
              "🔍 eb-mismatch want="
                  + hex12(point.ebHash())
                  + " got="
                  + hex12(served)
                  + " slot="
                  + point.slot()
                  + " refs="
                  + eb.references().size()
                  + " bytes="
                  + eb.ebBytes().length
                  + " peer="
                  + peerLabel);
      return ClosureFetchOutcome.EB_MISMATCH; // corrupt/mispaired — the caller decides
    }
    if (wire.atLeast(WireGeneration.W41)) {
      if (maxEbTxsSizeAt == null) {
        skipWithoutClosureBound(point);
        return ClosureFetchOutcome.CLOSURE_INCOMPLETE;
      }
      // A dial states no offer size. The closure bound is the check upstream makes on every
      // received body (840e789b LeiosDemoLogic.hs:901-913,1171-1172).
      checkW41Body(point, eb, NO_OFFERED_SIZE, maxEbTxsSizeAt.applyAsLong(point.slot()), store);
    }
    if (store.block(point).isEmpty() && !eb.references().isEmpty()) {
      store.putEb(point, eb); // an empty EB is settled by pullClosure, never stored (ZD48)
    }
    ClosurePull closure =
        pullClosureGated(
            fetch, point, eb, store, replyTimeoutNanos, NO_PULL_BUDGET_NANOS, wire, control);
    if (pull != null) {
      pull.verified(closure.verified());
    }
    if (store.hasTxs(point)) {
      return ClosureFetchOutcome.SERVED;
    }
    return closure.deferred()
        ? ClosureFetchOutcome.ADMISSION_DEFERRED
        : ClosureFetchOutcome.CLOSURE_INCOMPLETE;
  }

  /** First 12 hex chars of a hash — enough to join records, short enough to grep. */
  private static String hex12(byte[] hash) {
    String hex = HexFormat.of().formatHex(hash);
    return hex.length() <= 12 ? hex : hex.substring(0, 12);
  }

  /**
   * Reply deadline for the targeted fetch — a peer skipping a missing-EB reply must not hang it.
   * Public because the multi-source backstop sweep applies the SAME per-source deadline: each peer
   * in the sweep gets a full targeted fetch, not a divided slice of one.
   */
  public static final long TARGETED_REPLY_TIMEOUT_NANOS = 10_000_000_000L;

  /**
   * <b>Total</b> wall-clock budget for the on-offer closure pull that runs on the STANDING notify
   * thread (N-TXS, adversarial review 2026-09-18).
   *
   * <p><b>Why a budget and not just a reply deadline.</b> The notify loop drains one item at a
   * time, so an offer's closure pull and the {@code Votes} batch behind it share a thread. {@link
   * #TARGETED_REPLY_TIMEOUT_NANOS} bounds ONE reply at 10 s — already more than twice the whole
   * Leios vote window ({@code [announce+3, announce+7]}, ~4 s on 1 s slots) — and {@link
   * #pullClosure} issues up to {@link #MAX_CLOSURE_ATTEMPTS} rounds of byte-budgeted batches, so a
   * peer that answers each batch slowly-but-in-time blocks for the SUM of those deadlines. Either
   * way every vote queued behind the pull arrives past usefulness: lost on-chain credit, and the
   * own-vote seeding fix negated, because a reconnecting subscriber's seeded votes wait here too.
   *
   * <p><b>Why the pull stays on the standing link at all</b> (rather than moving to the puller the
   * way a bare {@code BlockOffer} did). The reason {@code BlockOffer} moved is the upstream
   * error-kill: naming a tx the peer does not hold raises a Haskell {@code error} that resets the
   * connection. A {@code BlockTxsOffer} is the peer's completeness signal, so that hazard is absent
   * — and the standing link is the cheapest route left inside the window: it is already open and
   * handshaked to a peer that has just declared it holds these bytes, where a ladder rung must dial
   * and handshake a throwaway connection first. The fetch channel is also a single sequential
   * request/response channel shared with {@link #fetchBlockOrNull}, so the pull cannot simply be
   * handed to another thread on this same link. Bounding it is what makes keeping it safe.
   *
   * <p><b>The value</b> is {@link LeiosClosurePuller#IN_WINDOW_REPLY_TIMEOUT_NANOS} — deliberately
   * the same number the ladder already gives an attempt that can still make the vote window, rather
   * than a second, independently-drifting notion of "in time". Anything the budget does not finish
   * is escalated to the throwaway ladder, off this thread, exactly as a short reply always was.
   *
   * <p>This constant is the default; the live budget is the puller's {@link
   * LeiosClosurePuller#inWindowReplyNanos()}, so {@link
   * LeiosClosureHedge#IN_WINDOW_REPLY_MS_PROPERTY} moves the ladder and this budget together.
   */
  public static final long STANDING_OFFER_PULL_BUDGET_NANOS =
      LeiosClosurePuller.IN_WINDOW_REPLY_TIMEOUT_NANOS;

  /** No total budget: {@link #pullClosure} is bounded only by its per-reply deadline. */
  private static final long NO_PULL_BUDGET_NANOS = Long.MAX_VALUE;

  /** WS81: the per-connection role a peer's EB-layer body that fails its check is counted under. */
  static final String EB_BODY_CHECK_ROLE = "leios-eb-body-check";

  /**
   * WS81 item 1 (owner decision 2026-10-01): a peer's EB-layer body — an EB body or a closure's txs
   * — failed its check: its decode or its hash threw, an exception (a malformed body) or an {@link
   * Error}. It ends THIS connection: the standing loop ({@link #follow}) and the ladder's throwaway
   * fetch ({@link #fetchClosureOutcome}) count it under {@link #EB_BODY_CHECK_ROLE}, log it with
   * the peer, and go on; it never reaches the node-wide thread they run on, so it never halts the
   * node.
   *
   * <p><b>Upstream.</b> The Leios prototype checks an EB body and a closure's txs on the per-peer
   * LeiosFetch client thread ({@code ouroboros-consensus-leios} {@code 6dc84b8} {@code
   * LeiosDemoLogic.hs:563-568}, {@code :584-590}) and raises an {@code error} on a mismatch ({@code
   * :676-681}, {@code :846-855}), which ends that connection. A hash that does not match stays the
   * routine negative it is here (the prototype answers "not held" with an empty body, see {@link
   * ClosureFetchOutcome#EB_ABSENT}); only a check that throws ends the connection.
   *
   * <p>A closure tx body that does not hash to its EB reference is NOT a routine negative: at the
   * pinned ouroboros-consensus {@code e77b540d0} it is {@code JobCommitmentMismatch}, which ends
   * the connection ({@link ClosureCommitment}, BF-3), so it throws the subclass {@link
   * ClosureCommitment.Mismatch}.
   */
  static class EbBodyRejected extends ProtocolException {
    EbBodyRejected(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * {@link #checkW41Body}'s offered size for a body fetched on a closure offer, which states none.
   */
  static final long NO_OFFERED_SIZE = -1L;

  /**
   * rc-2026w41: hold a peer's EB body that hashes to the point it was fetched for to the two checks
   * upstream makes on its arrival ({@code processLeiosBlock}, ouroboros-consensus {@code 5cc95f4c},
   * {@code ouroboros-consensus/src/ouroboros-consensus/LeiosDemoLogic.hs:896-1170}):
   *
   * <ul>
   *   <li>its reference-list size ({@code encodeLeiosEbSize}, {@link
   *       DemoLeiosFetch#announcedEbSize}) must equal the size the peer's body offer stated ({@code
   *       :939-941}, {@code ExnLeiosBlockWrongSize} at {@code :1166-1168});
   *   <li>the transaction sizes it declares may sum to at most {@code maxEbTxsSize}, the {@code
   *       maxEndorserBlockTxsSize} in force at its slot ({@code :907-912}, {@code
   *       ExnLeiosClosureTooBig} at {@code :1169-1170}).
   * </ul>
   *
   * <p>Either failure ends the connection ({@link EbBodyRejected}); upstream throws both only after
   * it has dealt with the body ({@code :1960-1981}). A body of the wrong size is stored first: its
   * hash proves these are the EB's bytes, so refusing them would let a peer deny the node an EB by
   * misstating its offer. A body over the closure bound is never stored, so it is neither offered
   * on nor its closure fetched ({@code :996-1012}). When both fail, the size is reported, as
   * upstream checks it first.
   *
   * @param offeredSize the size the body offer stated, or {@link #NO_OFFERED_SIZE} for a body
   *     fetched on a closure offer
   * @throws EbBodyRejected when a check fails
   */
  static void checkW41Body(
      DemoPoint point,
      DemoLeiosFetch.Block eb,
      long offeredSize,
      long maxEbTxsSize,
      LeiosRelayStore store) {
    java.util.List<DemoLeiosFetch.TxRef> refs = eb.references();
    // Open-addressed duplicate-hash index over the reference positions (slot holds refIndex + 1,
    // 0 = empty): no per-hash ByteBuffer or HashSet node. Full bytes are compared on hash hits,
    // so the verdict matches the set exactly.
    int cap = 16;
    while (cap < refs.size() * 2) {
      cap <<= 1;
    }
    int mask = cap - 1;
    int[] seenSlot = new int[cap];
    // One pass over the reference list: the duplicate-hash check plus the announced-size and
    // closure-byte accumulations (the same sums announcedEbSize/totalTxBytes compute), so a body
    // with a repeated hash fails before any sizing work and a good body is sized while scanning.
    long size = DemoLeiosFetch.cborIntBytesSize(refs.size());
    long closure = 0;
    for (int i = 0; i < refs.size(); i++) {
      DemoLeiosFetch.TxRef ref = refs.get(i);
      byte[] hash = ref.txHash();
      int s = Arrays.hashCode(hash) & mask;
      while (seenSlot[s] != 0) {
        if (Arrays.equals(refs.get(seenSlot[s] - 1).txHash(), hash)) {
          throw w41BodyRejected(
              point,
              "its reference list repeats tx hash "
                  + java.util.HexFormat.of().formatHex(hash)
                  + " (MsgLeiosBlock duplicate tx hashes)");
        }
        s = (s + 1) & mask;
      }
      seenSlot[s] = i + 1;
      size += 34 + DemoLeiosFetch.cborIntBytesSize(ref.txSize());
      closure += ref.txSize();
    }
    boolean wrongSize = offeredSize != NO_OFFERED_SIZE && size != offeredSize;
    boolean tooBig = closure > maxEbTxsSize;
    if (wrongSize) {
      if (!tooBig) {
        store.putEb(point, eb);
      }
      throw w41BodyRejected(
          point,
          "its size "
              + size
              + " is not the offered size "
              + offeredSize
              + " (ExnLeiosBlockWrongSize)");
    }
    if (tooBig) {
      throw w41BodyRejected(
          point,
          "its closure declares "
              + closure
              + " transaction bytes, above maxEndorserBlockTxsSize "
              + maxEbTxsSize
              + " (ExnLeiosClosureTooBig)");
    }
  }

  /**
   * rc-2026w41: an offer whose closure bound is not known is not fetched. Upstream requests a body
   * only with the bound forecast for its slot, and leaves an offer outside the forecast range for a
   * later round ({@code assignBody}, {@code LeiosDemoLogic.hs:575-583} at {@code 5cc95f4c}).
   */
  private static void skipWithoutClosureBound(DemoPoint point) {
    LOG.log(
        System.Logger.Level.WARNING,
        "🌿 LeiosFetch: no maxEndorserBlockTxsSize known for offered " + point + " — not fetched");
  }

  /** AD109 gate property: reject a closure reply whose tx count differs from its index count. */
  static final String CLOSURE_COUNT_ENFORCE_PROPERTY = "cardano.bean.leios.closure-count.enforce";

  private static final java.util.concurrent.atomic.LongAdder CLOSURE_COUNT_DISAGREEMENTS =
      new java.util.concurrent.atomic.LongAdder();

  /**
   * BF-3: closure replies rejected whole because a pending tx body did not hash to its EB reference
   * (upstream {@code JobCommitmentMismatch}); each also ended its connection.
   */
  public static long closureCommitmentMismatches() {
    return ClosureCommitment.mismatches();
  }

  /** AD109: how many closure replies had a tx count different from the selected-index count. */
  public static long closureCountDisagreements() {
    return CLOSURE_COUNT_DISAGREEMENTS.sum();
  }

  /** Read per call (not cached) so a test can flip it; default off. */
  private static boolean closureCountEnforce() {
    return Boolean.getBoolean(CLOSURE_COUNT_ENFORCE_PROPERTY);
  }

  private static EbBodyRejected w41BodyRejected(DemoPoint point, String reason) {
    return new EbBodyRejected(
        "Leios EB-layer body check failed at " + point + ": " + reason,
        new ProtocolException("LeiosFetch: an EB body " + reason));
  }

  /**
   * Run one check of a peer's EB-layer body (decode or hash) as per-connection work: anything it
   * throws becomes an {@link EbBodyRejected}.
   */
  private static <T> T checkBody(DemoPoint point, java.util.function.Supplier<T> check) {
    try {
      return check.get();
    } catch (Throwable failed) {
      throw new EbBodyRejected(
          "Leios EB-layer body check failed at " + point + ": " + failed, failed);
    }
  }

  /** The EB body's hash, computed as a per-connection body check ({@link #checkBody}). */
  private static byte[] ebHashOf(DemoPoint point, DemoLeiosFetch.Block eb) {
    return checkBody(point, eb::computeEbHash);
  }

  /** Count and log a per-connection body-check failure; the connection is already closed. */
  static void countRejected(String peer, RuntimeException failed) {
    if (failed instanceof EbBodyRejected rejected) {
      PeerThreadFailures.connectionFailed(EB_BODY_CHECK_ROLE, peer, rejected.getCause(), () -> {});
    }
  }

  /**
   * WS81 test seam: decodes one LeiosFetch reply — an EB body or a closure's txs. Always {@link
   * DemoLeiosFetch#decode} outside a test; a test swaps it with {@link
   * #useFetchReplyDecoderForTest} to raise a failure inside the body check and restores it after.
   */
  private static volatile java.util.function.Function<byte[], DemoLeiosFetch> fetchReplyDecoder =
      DemoLeiosFetch::decode;

  /**
   * Swap the fetch-reply decoder (WS81 test seam). {@code null} restores the production decoder.
   *
   * @return the previous decoder, for the test to restore
   */
  static java.util.function.Function<byte[], DemoLeiosFetch> useFetchReplyDecoderForTest(
      java.util.function.Function<byte[], DemoLeiosFetch> decoder) {
    java.util.function.Function<byte[], DemoLeiosFetch> previous = fetchReplyDecoder;
    fetchReplyDecoder = decoder == null ? DemoLeiosFetch::decode : decoder;
    return previous;
  }

  /**
   * A block fetch that returns {@code null} instead of throwing OR hanging: the demo-fetch
   * responder legitimately sends NO reply for an EB body it does not hold (#126), so the reply wait
   * is bounded (WP15 — the standing follow loop is bounded too). WS81: a reply that arrived but
   * fails to decode is not "no reply" — it is the peer's body failing its check, and it throws
   * {@link EbBodyRejected}, which ends the connection.
   */
  private static DemoLeiosFetch.Block fetchBlockOrNull(
      MuxChannel fetch, DemoPoint point, long replyTimeoutNanos) {
    return fetchBody(fetch, point, replyTimeoutNanos, WireGeneration.W36, null, null).block();
  }

  /**
   * A body fetch's result: the body, or {@code null}; {@code deferred} when BF-5 admission refused
   * to send the request (no reply was asked for, so the peer is not at fault).
   *
   * <p>{@code copy} is the BF-5 body copy, still held when the body came off the wire: the caller
   * closes this reply once it has stored (or rejected) the body, so no other attempt is admitted
   * for the body in the window between the reply and the store holding it.
   */
  private record BodyReply(
      DemoLeiosFetch.Block block, boolean deferred, LeiosFetchAdmission.Copy copy)
      implements AutoCloseable {
    static final BodyReply NONE = new BodyReply(null, false, null);
    static final BodyReply DEFERRED = new BodyReply(null, true, null);

    static BodyReply held(DemoLeiosFetch.Block block) {
      return new BodyReply(block, false, null);
    }

    @Override
    public void close() {
      if (copy != null) {
        copy.close();
      }
    }
  }

  /**
   * The one EB-body request. With {@code store}'s admission on (BF-5, {@link LeiosFetchAdmission}):
   * a body the store already holds is used as is and never requested; otherwise the request waits
   * for a copy of the body (one primary, a hedge only once every other copy has stalled) and for
   * its reply bytes under the node-wide budget, and stops waiting the moment the body lands from
   * another copy. A reply that arrives after the body landed elsewhere is dropped undecoded and
   * counted. {@code store == null} or admission off is exactly the pre-BF-5 request.
   */
  private static BodyReply fetchBody(
      MuxChannel fetch,
      DemoPoint point,
      long replyTimeoutNanos,
      WireGeneration wire,
      PullControl control,
      LeiosRelayStore store) {
    LeiosFetchAdmission admission = store == null ? null : store.fetchAdmission();
    boolean gated = admission != null && admission.enabled();
    if (gated) {
      java.util.Optional<DemoLeiosFetch.Block> held = store.block(point);
      if (held.isPresent()) {
        return BodyReply.held(held.get()); // never re-request a body we hold
      }
    }
    if (control != null && control.stop.getAsBoolean()) {
      control.stopped = true; // nothing sent: a kept channel stays in step
      return BodyReply.NONE;
    }
    java.util.function.BooleanSupplier stop =
        control != null ? control.stop : LeiosFetchAdmission.interrupted();
    LeiosFetchAdmission.Copy copy = null;
    if (gated) {
      copy =
          admission.enter(
              LeiosFetchAdmission.Kind.BODY,
              point,
              admission.deadlineAfter(replyTimeoutNanos),
              () -> store.block(point).isPresent(),
              stop);
      if (copy == null) {
        return heldOrDeferred(store, point, stop, control);
      }
    }
    boolean handedOver = false;
    try {
      if (copy != null) {
        if (!copy.request(
            LeiosFetchAdmission.BODY_RESERVATION_BYTES,
            admission.deadlineAfter(replyTimeoutNanos),
            stop)) {
          return heldOrDeferred(store, point, stop, control);
        }
        if (control != null && control.stop.getAsBoolean()) {
          control.stopped = true; // stopped while admitted, before sending: still in step
          return BodyReply.NONE;
        }
      }
      byte[] reply;
      try {
        fetch.send(new DemoLeiosFetch.BlockRequest(point).encode(wire));
      } catch (RuntimeException e) {
        return BodyReply.NONE;
      }
      try {
        reply = fetch.receiveItem(replyTimeoutNanos);
      } catch (RuntimeException e) {
        if (control != null) {
          control.owedReplies++; // the request went out; its reply may still come
        }
        return BodyReply.NONE;
      }
      if (copy != null) {
        copy.replied();
      }
      ClosurePullTimers.Pull pull = ClosurePullTimers.current();
      if (pull != null) {
        pull.received(reply.length);
      }
      if (gated) {
        java.util.Optional<DemoLeiosFetch.Block> held = store.block(point);
        if (held.isPresent()) {
          // Another copy landed the body while this reply was in flight: the reply is read (the
          // channel stays in step) but neither decoded nor hashed.
          admission.redundantDiscarded();
          return BodyReply.held(held.get());
        }
      }
      if (checkBody(point, () -> decodeFetchReply(reply, wire))
          instanceof DemoLeiosFetch.Block block) {
        handedOver = true; // the caller closes the copy once the body is stored or rejected
        return new BodyReply(block, false, copy);
      }
      return BodyReply.NONE;
    } finally {
      if (copy != null && !handedOver) {
        copy.close();
      }
    }
  }

  /**
   * After a refused admission: the stored body if another copy landed it; nothing (as before BF-5)
   * if the caller stopped the attempt; else deferred.
   */
  private static BodyReply heldOrDeferred(
      LeiosRelayStore store,
      DemoPoint point,
      java.util.function.BooleanSupplier stop,
      PullControl control) {
    java.util.Optional<DemoLeiosFetch.Block> held = store.block(point);
    if (held.isPresent()) {
      return BodyReply.held(held.get());
    }
    if (stop.getAsBoolean()) {
      if (control != null) {
        control.stopped = true; // nothing sent: a kept channel stays in step
      }
      return BodyReply.NONE;
    }
    return BodyReply.DEFERRED;
  }

  /**
   * W36 keeps the {@link #useFetchReplyDecoderForTest} seam. A later generation decodes on its own
   * table, so a test decoder installed for the W36 body check cannot rewrite a W42 reply.
   */
  private static DemoLeiosFetch decodeFetchReply(byte[] reply, WireGeneration wire) {
    if (wire == WireGeneration.W36) {
      return fetchReplyDecoder.apply(reply);
    }
    return DemoLeiosFetch.decode(reply, wire);
  }

  /**
   * Drain up to {@code maxNotifications} notifications, fetching + verifying + storing each offer.
   * Every EB whose closure the store does not yet hold is pulled to COMPLETION proactively (see the
   * class doc — offers for txs are not required and, on w27+, may never come).
   */
  public static Stats followInto(
      MuxChannel notify, MuxChannel fetch, LeiosRelayStore store, int maxNotifications) {
    return followInto(notify, fetch, store, maxNotifications, TARGETED_REPLY_TIMEOUT_NANOS);
  }

  /**
   * As {@link #followInto(MuxChannel, MuxChannel, LeiosRelayStore, int)}, speaking {@code wire}.
   * {@link WireGeneration#W36} is that method. A later generation holds offers to the offer
   * discipline and, when {@code maxEbTxsSizeAt} is null, fetches no EB body.
   */
  public static Stats followInto(
      MuxChannel notify,
      MuxChannel fetch,
      LeiosRelayStore store,
      int maxNotifications,
      WireGeneration wire,
      java.util.function.LongUnaryOperator maxEbTxsSizeAt) {
    java.util.Objects.requireNonNull(wire, "wire");
    if (!wire.atLeast(WireGeneration.W41)) {
      return followInto(notify, fetch, store, maxNotifications);
    }
    if (maxEbTxsSizeAt == null) {
      return followInto(
          notify,
          fetch,
          store,
          maxNotifications,
          TARGETED_REPLY_TIMEOUT_NANOS,
          null,
          null,
          LeiosVoteDedupGate.DISABLED,
          LeiosVoteTrace.Hop.OFF,
          wire);
    }
    return followInto(
        notify,
        fetch,
        store,
        maxNotifications,
        TARGETED_REPLY_TIMEOUT_NANOS,
        null,
        null,
        LeiosVoteDedupGate.DISABLED,
        LeiosVoteTrace.Hop.OFF,
        wire,
        new LeiosOfferDiscipline.Receiver(LeiosOfferDiscipline.ORIGIN),
        maxEbTxsSizeAt);
  }

  /**
   * As above with an explicit fetch-reply deadline (test seam). <b>WP15 — the fetch replies on the
   * STANDING connection are bounded too</b>: the w27+ responder legitimately sends NO reply for
   * content it does not hold (#126 skip semantics — a body it never retained, a closure it never
   * completed), and the previous unbounded {@code receiveItem()} wedged the whole follow loop in
   * AWAIT until the peer reset the TCP (live: every post-reconnect session died after ONE fetch
   * round — {@code p19 r1/s2 AWAIT} — so no peer closure landed and every fresh announcing RB
   * classified no-closure; votes froze). A timed-out offer is SKIPPED (loudly) and the notify loop
   * continues — never a wedge. Only the fetch replies are bounded; the notify receive stays the
   * standing wait for the next offer.
   */
  public static Stats followInto(
      MuxChannel notify,
      MuxChannel fetch,
      LeiosRelayStore store,
      int maxNotifications,
      long replyTimeoutNanos) {
    return followIntoImpl(
        notify,
        fetch,
        store,
        maxNotifications,
        replyTimeoutNanos,
        null,
        null,
        LeiosVoteDedupGate.DISABLED,
        LeiosVoteTrace.Hop.OFF,
        WireGeneration.W36,
        null,
        null);
  }

  /**
   * As above with a {@link LeiosClosurePuller} — the closure-loss RCA strategy (see the puller's
   * class doc): a bare {@code BlockOffer}'s closure is NEVER pulled on this standing link (an
   * un-offered pull can hit the upstream connection-killing {@code error}); it is handed to the
   * puller (defer-then-pull, then a throwaway-connection retry ladder). A {@code BlockTxsOffer}
   * still pulls on the standing link — the offer implies the peer holds the closure, so that pull
   * cannot hit the error — but only for {@link #STANDING_OFFER_PULL_BUDGET_NANOS}, because this
   * thread also drains the votes; a standing pull that overruns that budget, or that still leaves
   * the closure incomplete, escalates to the puller's ladder.
   */
  public static Stats followInto(
      MuxChannel notify,
      MuxChannel fetch,
      LeiosRelayStore store,
      int maxNotifications,
      long replyTimeoutNanos,
      LeiosClosurePuller puller) {
    java.util.Objects.requireNonNull(puller, "puller");
    return followIntoImpl(
        notify,
        fetch,
        store,
        maxNotifications,
        replyTimeoutNanos,
        puller,
        null,
        LeiosVoteDedupGate.DISABLED,
        LeiosVoteTrace.Hop.OFF,
        WireGeneration.W36,
        null,
        null);
  }

  /** As above, also touching {@code activity} per drained notification (watchdog + rotation). */
  static Stats followInto(
      MuxChannel notify,
      MuxChannel fetch,
      LeiosRelayStore store,
      int maxNotifications,
      long replyTimeoutNanos,
      LeiosClosurePuller puller,
      NotifyActivity activity) {
    return followInto(
        notify,
        fetch,
        store,
        maxNotifications,
        replyTimeoutNanos,
        puller,
        activity,
        LeiosVoteDedupGate.DISABLED);
  }

  /**
   * As above, passing every vote batch through {@code voteGate} before it reaches the store. The
   * standing link needs the gate for the same reason the intake links do: with the offer graph
   * armed the same network vote arrives on many links, and {@code putVotes} re-broadcasts each
   * batch to every downstream subscriber. {@link LeiosVoteDedupGate#DISABLED} is the pass-through.
   */
  static Stats followInto(
      MuxChannel notify,
      MuxChannel fetch,
      LeiosRelayStore store,
      int maxNotifications,
      long replyTimeoutNanos,
      LeiosClosurePuller puller,
      NotifyActivity activity,
      LeiosVoteDedupGate voteGate) {
    return followInto(
        notify,
        fetch,
        store,
        maxNotifications,
        replyTimeoutNanos,
        puller,
        activity,
        voteGate,
        LeiosVoteTrace.Hop.OFF);
  }

  /**
   * As above, stamping {@code hop=recv} for every vote that arrives on this link ({@link
   * LeiosVoteTrace.Hop}).
   *
   * <p>This is the inbound counterpart of the {@code hop=serve} probe in {@link
   * DemoLeiosNotifyServer}: joined on {@code (rb, seat)} the pair times a full round trip of one of
   * our own votes over this route, which is the only propagation measurement available while the
   * certifier that freezes the certificate runs on somebody else's machine. {@link
   * LeiosVoteTrace.Hop#OFF} is the default of every other overload and emits nothing.
   */
  static Stats followInto(
      MuxChannel notify,
      MuxChannel fetch,
      LeiosRelayStore store,
      int maxNotifications,
      long replyTimeoutNanos,
      LeiosClosurePuller puller,
      NotifyActivity activity,
      LeiosVoteDedupGate voteGate,
      LeiosVoteTrace.Hop voteHop) {
    java.util.Objects.requireNonNull(puller, "puller");
    return followIntoImpl(
        notify,
        fetch,
        store,
        maxNotifications,
        replyTimeoutNanos,
        puller,
        activity,
        voteGate,
        voteHop,
        WireGeneration.W36,
        null,
        null);
  }

  /**
   * As above, reading {@code notify} on {@code wire}'s LeiosNotify ({@link
   * LeiosNotifyConsumer#reply}): under {@link WireGeneration#W41} a {@code MsgDone} without our
   * {@code MsgQuit}, or a {@code MsgCanceled} before it, throws. {@code puller} is nullable here
   * (null ⇒ the legacy inline pull). LeiosFetch requests on {@code fetch} use {@code wire}'s table.
   * This overload builds a fresh {@link LeiosOfferDiscipline.Receiver}. A caller that follows one
   * connection over several batches passes that connection's receiver to the overload below, so an
   * announcement in one batch still covers an offer in the next. Under W41 no closure bound is
   * known here, so no EB body is fetched ({@link #skipWithoutClosureBound}); the overload that
   * takes {@code maxEbTxsSizeAt} fetches.
   */
  static Stats followInto(
      MuxChannel notify,
      MuxChannel fetch,
      LeiosRelayStore store,
      int maxNotifications,
      long replyTimeoutNanos,
      LeiosClosurePuller puller,
      NotifyActivity activity,
      LeiosVoteDedupGate voteGate,
      LeiosVoteTrace.Hop voteHop,
      WireGeneration wire) {
    return followInto(
        notify,
        fetch,
        store,
        maxNotifications,
        replyTimeoutNanos,
        puller,
        activity,
        voteGate,
        voteHop,
        wire,
        new LeiosOfferDiscipline.Receiver(LeiosOfferDiscipline.ORIGIN));
  }

  /**
   * As above, holding a W41 producer's offers to the offer discipline through {@code offers}, the
   * connection's state: an offer that breaks it throws before anything is fetched for it. No
   * closure bound is known here, so under {@link WireGeneration#W41} no EB body is fetched; the
   * overload below takes the bound.
   */
  static Stats followInto(
      MuxChannel notify,
      MuxChannel fetch,
      LeiosRelayStore store,
      int maxNotifications,
      long replyTimeoutNanos,
      LeiosClosurePuller puller,
      NotifyActivity activity,
      LeiosVoteDedupGate voteGate,
      LeiosVoteTrace.Hop voteHop,
      WireGeneration wire,
      LeiosOfferDiscipline.Receiver offers) {
    return followIntoImpl(
        notify,
        fetch,
        store,
        maxNotifications,
        replyTimeoutNanos,
        puller,
        activity,
        voteGate,
        voteHop,
        wire,
        java.util.Objects.requireNonNull(offers, "offers"),
        null);
  }

  /**
   * As above, holding each EB body a W41 peer serves to the rc-2026w41 arrival checks ({@link
   * #checkW41Body}): its reference-list size must be the size its offer stated, and its closure may
   * declare at most {@code maxEbTxsSizeAt.applyAsLong(slot)} transaction bytes, the {@code
   * maxEndorserBlockTxsSize} in force at the EB's slot. A body that fails either ends the
   * connection.
   */
  static Stats followInto(
      MuxChannel notify,
      MuxChannel fetch,
      LeiosRelayStore store,
      int maxNotifications,
      long replyTimeoutNanos,
      LeiosClosurePuller puller,
      NotifyActivity activity,
      LeiosVoteDedupGate voteGate,
      LeiosVoteTrace.Hop voteHop,
      WireGeneration wire,
      LeiosOfferDiscipline.Receiver offers,
      java.util.function.LongUnaryOperator maxEbTxsSizeAt) {
    return followIntoImpl(
        notify,
        fetch,
        store,
        maxNotifications,
        replyTimeoutNanos,
        puller,
        activity,
        voteGate,
        voteHop,
        wire,
        java.util.Objects.requireNonNull(offers, "offers"),
        java.util.Objects.requireNonNull(maxEbTxsSizeAt, "maxEbTxsSizeAt"));
  }

  /**
   * Shared drain loop; {@code puller} is nullable — null ⇒ the legacy inline WP4 pull. {@code
   * offers} and {@code maxEbTxsSizeAt} are read only under {@link WireGeneration#W41}; the W36
   * callers pass {@code null}. A null {@code maxEbTxsSizeAt} under W41 means no closure bound is
   * known for any slot. One request outstanding and every offer handled inline: the loop as it
   * always was.
   */
  private static Stats followIntoImpl(
      MuxChannel notify,
      MuxChannel fetch,
      LeiosRelayStore store,
      int maxNotifications,
      long replyTimeoutNanos,
      LeiosClosurePuller puller,
      NotifyActivity activity,
      LeiosVoteDedupGate voteGate,
      LeiosVoteTrace.Hop voteHop,
      WireGeneration wire,
      LeiosOfferDiscipline.Receiver offers,
      java.util.function.LongUnaryOperator maxEbTxsSizeAt) {
    return followIntoImpl(
        notify,
        fetch,
        store,
        maxNotifications,
        replyTimeoutNanos,
        puller,
        activity,
        voteGate,
        voteHop,
        wire,
        offers,
        maxEbTxsSizeAt,
        LeiosNotifyWindow.single(),
        null);
  }

  /**
   * As above on a pipelined connection: {@code window} is the connection's request window ({@link
   * LeiosNotifyWindow}, spanning its batches) and {@code offerWorker}, when non-null, takes every
   * offer that would fetch off this loop ({@link LeiosNotifyOfferWorker}); it needs a {@code
   * puller}, the ladder a spilled offer goes to. With a worker, the {@link Stats} of a batch count
   * its votes only: the offers' EBs and closures are stored by the worker, after the batch.
   */
  static Stats followIntoImpl(
      MuxChannel notify,
      MuxChannel fetch,
      LeiosRelayStore store,
      int maxNotifications,
      long replyTimeoutNanos,
      LeiosClosurePuller puller,
      NotifyActivity activity,
      LeiosVoteDedupGate voteGate,
      LeiosVoteTrace.Hop voteHop,
      WireGeneration wire,
      LeiosOfferDiscipline.Receiver offers,
      java.util.function.LongUnaryOperator maxEbTxsSizeAt,
      LeiosNotifyWindow window,
      LeiosNotifyOfferWorker offerWorker) {
    if (offerWorker != null) {
      java.util.Objects.requireNonNull(puller, "an offer worker spills to the puller");
    }
    OfferTally tally = new OfferTally();
    int votes = 0;
    // L-BODY10S: the EB BODY fetch runs on this same standing thread, ahead of the closure pull
    // N-TXS budgeted, so the 10 s per-reply deadline kept the hole that budget was meant to close:
    // a peer that offers a point and never answers MsgLeiosBlockRequest stalls every item queued
    // behind the offer — the Votes batch, and a reconnecting subscriber's seeded batch — for 10 s
    // against a ~4 s vote window. Whenever there IS a ladder to hand the point to, the standing
    // link gets ONE window-sized attempt (the same budget, for the same reason) and the remainder
    // is escalated off this thread. A puller-less caller (deep catch-up / loopback) has no ladder
    // and no vote window, so it keeps the full per-reply deadline: budgeting it would only lose
    // bodies.
    long bodyReplyTimeoutNanos =
        puller == null
            ? replyTimeoutNanos
            : Math.min(replyTimeoutNanos, puller.inWindowReplyNanos());
    for (int i = 0; i < maxNotifications; i++) {
      byte[] item = window.receive(notify, wire);
      if (activity != null) {
        activity.lastNanos.set(System.nanoTime()); // the inactivity watchdog's heartbeat
      }
      // The seen flag is claimed before decoding, as before the diagnostics existed: a first
      // item that fails to decode must still count as seen for rotation. Only the KIND line
      // waits for the decode; the disarmed legacy line keeps its old position.
      boolean first = activity != null && activity.seen.compareAndSet(false, true);
      boolean armed = LeiosNotifyDiag.enabled();
      if (first && !armed && activity != null) {
        LOG.log(
            System.Logger.Level.INFO,
            LeiosNotifyDiag.legacyFirstNotificationLine("standing", activity.peerLabel));
      }
      DemoLeiosNotify message = LeiosNotifyConsumer.reply(item, wire, offers);
      if (first && armed && activity != null) {
        // Decoded first so the armed diagnostic names the KIND (and, for an announcement,
        // whether a fetch started or why it was skipped).
        LOG.log(
            System.Logger.Level.INFO,
            LeiosNotifyDiag.firstNotificationLine(
                "standing",
                activity.peerLabel,
                message,
                LeiosNotifyDiag.standingFetchNote(
                    message,
                    wire.atLeast(WireGeneration.W41),
                    maxEbTxsSizeAt != null,
                    offerWorker != null)));
      }
      window.observe(message);
      switch (message) {
        case DemoLeiosNotify.BlockOffer offer -> {
          if (wire.atLeast(WireGeneration.W41) && maxEbTxsSizeAt == null) {
            skipWithoutClosureBound(offer.point());
            break;
          }
          if (offerWorker != null) {
            // Off the loop: the worker's counts reach the link stats, not this batch's Stats.
            offerWorker.submit(
                new LeiosNotifyOfferWorker.Task(
                    offer.point(),
                    false,
                    () ->
                        onBlockOffer(
                            offer,
                            fetch,
                            store,
                            replyTimeoutNanos,
                            bodyReplyTimeoutNanos,
                            puller,
                            wire,
                            maxEbTxsSizeAt,
                            new OfferTally())));
          } else {
            onBlockOffer(
                offer,
                fetch,
                store,
                replyTimeoutNanos,
                bodyReplyTimeoutNanos,
                puller,
                wire,
                maxEbTxsSizeAt,
                tally);
          }
        }
        case DemoLeiosNotify.BlockTxsOffer txOffer -> {
          if (wire.atLeast(WireGeneration.W41) && maxEbTxsSizeAt == null) {
            skipWithoutClosureBound(txOffer.point());
            break;
          }
          if (offerWorker != null) {
            // Off the loop: the worker's counts reach the link stats, not this batch's Stats.
            offerWorker.submit(
                new LeiosNotifyOfferWorker.Task(
                    txOffer.point(),
                    true,
                    () ->
                        onBlockTxsOffer(
                            txOffer,
                            fetch,
                            store,
                            replyTimeoutNanos,
                            bodyReplyTimeoutNanos,
                            puller,
                            activity,
                            wire,
                            maxEbTxsSizeAt,
                            new OfferTally())));
          } else {
            onBlockTxsOffer(
                txOffer,
                fetch,
                store,
                replyTimeoutNanos,
                bodyReplyTimeoutNanos,
                puller,
                activity,
                wire,
                maxEbTxsSizeAt,
                tally);
          }
        }
        case DemoLeiosNotify.Votes v -> {
          // hop=recv, BEFORE the dedup gate and on the WIRE batch. The gate admits a vote on
          // whichever link delivers it first and drops the other twelve arrivals, so tracing
          // post-gate would collapse thirteen routes into one and time only the winner — the
          // opposite of the per-route round trip this probe exists to measure. n/pos then also
          // mean on this hop exactly what they mean on the serve hop: position in the REAL batch.
          voteHop.observe(v.votes());
          // The gate returns the caller's OWN list when it filtered nothing, so the disabled gate
          // deposits precisely what arrived — an empty batch included. An all-duplicate batch is
          // dropped whole rather than re-broadcast to every downstream subscriber.
          java.util.List<DemoLeiosNotify.Vote> admitted = voteGate.admit(v.votes());
          if (admitted == v.votes() || !admitted.isEmpty()) {
            store.putVotes(admitted);
            votes += admitted.size();
          }
        }
        case DemoLeiosNotify.Done ignored -> {
          // W36 only: under W41 a Done without our MsgQuit does not reach here.
          if (activity != null) {
            activity.peerDone.set(true);
          }
          return new Stats(tally.ebs, tally.txBatches, votes, tally.verifiedTxs);
        }
        case DemoLeiosNotify.BlockAnnouncement announcement -> {
          if (wire.atLeast(WireGeneration.W41)) {
            // The announcement already passed through the offer discipline (which decoded its
            // point), so the store reuses that decode instead of decoding the header again.
            store.putAnnouncement(
                announcement,
                offers != null
                    ? offers.announcedPointOf(announcement)
                    : LeiosOfferDiscipline.announcedPoint(announcement));
          }
        }
        default -> {
          /* bare announcement — nothing to fetch */
        }
      }
    }
    return new Stats(tally.ebs, tally.txBatches, votes, tally.verifiedTxs);
  }

  /** What the offers of one batch (or one off-loop offer) stored, for {@link Stats}. */
  static final class OfferTally {
    int ebs;
    int txBatches;
    int verifiedTxs;
  }

  /**
   * The standing link's offer worker, with the failure policy the same work has inline: a {@link
   * RuntimeException} ends THIS connection (counted under WS81 like the inline throw, then the mux
   * closes); an {@link Error} halts the node ({@link NodeFatal#HANDLER}), as it did on the
   * node-wide {@code leios-eb-fetch} thread and as it does on the closure ladder's threads. Closing
   * the worker closes the mux first, which is what ends a fetch in progress.
   */
  static LeiosNotifyOfferWorker standingOfferWorker(
      LeiosClosurePuller puller,
      LeiosRelayStore store,
      String peer,
      Mux mux,
      LeiosNotifyPipelineStats.Link stats) {
    return new LeiosNotifyOfferWorker(
        "leios-eb-offer-worker",
        LeiosNotifyOfferWorker.DEFAULT_CAPACITY,
        (point, closureOffer) -> spillOffer(puller, store, point, closureOffer),
        failed -> {
          countRejected(peer, failed);
          mux.close();
        },
        stats,
        NodeFatal.HANDLER,
        mux::close);
  }

  /**
   * The spill of an offer the standing link will not fetch itself ({@link LeiosNotifyOfferWorker}):
   * exactly the hand-off the inline loop makes when the body does not arrive inside its budget — a
   * bare offer is deferred ({@code ebOffered}), a closure offer goes to the ladder at once ({@code
   * escalate}).
   */
  static void spillOffer(
      LeiosClosurePuller puller, LeiosRelayStore store, DemoPoint point, boolean closureOffer) {
    if (store.hasTxs(point) || store.isSettledEmpty(point)) {
      return;
    }
    if (closureOffer) {
      puller.escalate(point);
    } else {
      puller.ebOffered(point);
    }
  }

  /** One {@code BlockOffer}: fetch the body on {@code fetch}, store it, hand the closure on. */
  static void onBlockOffer(
      DemoLeiosNotify.BlockOffer offer,
      MuxChannel fetch,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      long bodyReplyTimeoutNanos,
      LeiosClosurePuller puller,
      WireGeneration wire,
      java.util.function.LongUnaryOperator maxEbTxsSizeAt,
      OfferTally tally) {
    // BF-5: the body copy (if the body came off the wire) is held until it is stored or rejected.
    try (BodyReply body =
        fetchBody(fetch, offer.point(), bodyReplyTimeoutNanos, wire, null, store)) {
      onBlockOfferBody(
          offer,
          body.block(),
          fetch,
          store,
          replyTimeoutNanos,
          puller,
          wire,
          maxEbTxsSizeAt,
          tally);
    }
  }

  /** {@link #onBlockOffer} once the body request is answered ({@code eb} null: no usable reply). */
  private static void onBlockOfferBody(
      DemoLeiosNotify.BlockOffer offer,
      DemoLeiosFetch.Block eb,
      MuxChannel fetch,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      LeiosClosurePuller puller,
      WireGeneration wire,
      java.util.function.LongUnaryOperator maxEbTxsSizeAt,
      OfferTally tally) {
    if (eb == null) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 LeiosFetch: no EB-body reply for offered " + offer.point() + " — skipping");
      if (puller != null && !store.hasTxs(offer.point())) {
        // L-BODY10S: the body did not arrive inside the standing budget. Hand the point to
        // the throwaway ladder (which fetches the body itself before the closure) rather
        // than dropping it — otherwise the tighter budget would trade vote latency for lost
        // EBs. Deferred, exactly as a served bare offer is: an offer is not proof that any
        // peer holds the body yet.
        puller.ebOffered(offer.point());
      }
    } else if (Arrays.equals(ebHashOf(offer.point(), eb), offer.point().ebHash())) {
      if (wire.atLeast(WireGeneration.W41)) {
        checkW41Body(
            offer.point(),
            eb,
            offer.ebSize(),
            maxEbTxsSizeAt.applyAsLong(offer.point().slot()),
            store);
      }
      if (eb.references().isEmpty()) {
        // ZD48: settle it (pullClosure) without storing, offering or counting it.
        pullClosure(
            fetch, offer.point(), eb, store, replyTimeoutNanos, NO_PULL_BUDGET_NANOS, wire);
        return;
      }
      store.putEb(offer.point(), eb);
      tally.ebs++;
      if (puller != null) {
        // 2026-07-17 RCA: a bare BlockOffer does NOT imply the peer completed the closure
        // (missingEbTxs offers early); pulling it here can hit the upstream error-kill and
        // reset THIS standing link. Hand it to the puller: defer for the BlockTxsOffer,
        // then ladder on throwaway connections.
        if (!store.hasTxs(offer.point())) {
          puller.ebOffered(offer.point());
        }
      } else {
        // WP4 (legacy inline path — deep catch-up / loopback consumers without a dial
        // target): pull the FULL closure NOW — do not wait for a BlockTxsOffer that a w27+
        // peer sends only once its own closure completed (never, on a degraded net).
        int pulled =
            pullClosure(
                fetch, offer.point(), eb, store, replyTimeoutNanos, NO_PULL_BUDGET_NANOS, wire);
        tally.verifiedTxs += pulled;
        if (pulled > 0 && store.hasTxs(offer.point())) {
          tally.txBatches++;
        }
      }
    } else {
      // ZD6: a body that does not hash to the offered point is the routine "not yet" answer (the
      // empty-body sentinel) or a lying peer. Either way it is not this point's body, so treat
      // it exactly like no reply at all: hand the point to the ladder, which fetches a body
      // itself, instead of dropping it for the lifetime of the offer.
      logBodyMismatch(offer.point());
      if (puller != null && !store.hasTxs(offer.point())) {
        puller.ebOffered(offer.point());
      }
    }
  }

  /** Minimum gap between two WARNING lines about a mismatched EB body (the log is huge). */
  private static final long BODY_MISMATCH_LOG_GAP_NANOS = 10_000_000_000L;

  private static final java.util.concurrent.atomic.AtomicLong BODY_MISMATCH_LAST_LOG =
      new java.util.concurrent.atomic.AtomicLong(System.nanoTime() - BODY_MISMATCH_LOG_GAP_NANOS);
  private static final java.util.concurrent.atomic.AtomicLong BODY_MISMATCH_SUPPRESSED =
      new java.util.concurrent.atomic.AtomicLong();

  /** ZD6 log line, at WARNING at most once per gap (the rest are counted into the next line). */
  private static void logBodyMismatch(DemoPoint point) {
    long now = System.nanoTime();
    long last = BODY_MISMATCH_LAST_LOG.get();
    if (now - last >= BODY_MISMATCH_LOG_GAP_NANOS
        && BODY_MISMATCH_LAST_LOG.compareAndSet(last, now)) {
      long suppressed = BODY_MISMATCH_SUPPRESSED.getAndSet(0);
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 LeiosFetch: EB-body reply does not hash to offered "
              + point
              + " — skipping (+"
              + suppressed
              + " similar since the last line)");
    } else {
      BODY_MISMATCH_SUPPRESSED.incrementAndGet();
    }
  }

  /** One {@code BlockTxsOffer}: the body (stored or fetched), then the closure pull. */
  static void onBlockTxsOffer(
      DemoLeiosNotify.BlockTxsOffer txOffer,
      MuxChannel fetch,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      long bodyReplyTimeoutNanos,
      LeiosClosurePuller puller,
      NotifyActivity activity,
      WireGeneration wire,
      java.util.function.LongUnaryOperator maxEbTxsSizeAt,
      OfferTally tally) {
    // Reuse a body the store already holds (hash-verified at insert, like the
    // BlockOffer branch): the old path re-fetched it over the network every offer.
    DemoLeiosFetch.Block stored = store.block(txOffer.point()).orElse(null);
    // BF-5: a body that came off the wire keeps its copy until it is stored or rejected.
    try (BodyReply body =
        stored != null
            ? BodyReply.held(stored)
            : fetchBody(fetch, txOffer.point(), bodyReplyTimeoutNanos, wire, null, store)) {
      onBlockTxsOfferBody(
          txOffer,
          body.block(),
          stored != null,
          fetch,
          store,
          replyTimeoutNanos,
          puller,
          activity,
          wire,
          maxEbTxsSizeAt,
          tally);
    }
  }

  /** {@link #onBlockTxsOffer} once the body is known ({@code eb} null: no usable reply). */
  private static void onBlockTxsOfferBody(
      DemoLeiosNotify.BlockTxsOffer txOffer,
      DemoLeiosFetch.Block eb,
      boolean fromStore,
      MuxChannel fetch,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      LeiosClosurePuller puller,
      NotifyActivity activity,
      WireGeneration wire,
      java.util.function.LongUnaryOperator maxEbTxsSizeAt,
      OfferTally tally) {
    if (!fromStore) {
      if (eb == null) {
        LOG.log(
            System.Logger.Level.WARNING,
            "🌿 LeiosFetch: no EB-body reply for tx-offered " + txOffer.point() + " — skipping");
        if (puller != null && !store.hasTxs(txOffer.point())) {
          // L-BODY10S: as in the BlockOffer branch, but the peer has already declared the
          // closure complete, so there is nothing left to wait for — engage the ladder at
          // once (escalate, not ebOffered) on a throwaway connection, off this thread.
          puller.escalate(txOffer.point());
        }
        return;
      }
    }
    // One hash computation per offer: ebHashOf re-encodes and hashes the whole body.
    // The W41 gate stays on the sizing check only, as before. A stored body hashed to
    // this point at insert, so it matches without recomputing.
    boolean ebHashMatches =
        fromStore || Arrays.equals(ebHashOf(txOffer.point(), eb), txOffer.point().ebHash());
    if (wire.atLeast(WireGeneration.W41) && ebHashMatches) {
      // A closure offer states no size, so only the closure bound applies to this body.
      checkW41Body(
          txOffer.point(),
          eb,
          NO_OFFERED_SIZE,
          maxEbTxsSizeAt.applyAsLong(txOffer.point().slot()),
          store);
    }
    // #126 fetch-before-fold: we fetched the EB body here only to size its txs — RETAIN it so
    // the relay store is self-consistent. A BlockTxsOffer can arrive without a preceding
    // BlockOffer, which used to leave the store with txs but no body; a downstream fetch (or
    // the EbFoldingBlockSink fold via txsForSlot) would then request a body we never stored,
    // throwing "no EB body". Store it when absent + it hashes to the offered point (the same
    // guard the BlockOffer branch applies). Not counted in `ebsStored` — that tallies
    // BlockOffer-discovered EBs; this is a store-consistency repair.
    if (!fromStore
        && ebHashMatches
        && !eb.references().isEmpty()
        && store.block(txOffer.point()).isEmpty()) {
      store.putEb(txOffer.point(), eb);
    }
    if (!ebHashMatches) {
      // ZD6 (sibling arm): the peer declared the closure complete but sent a body that is not the
      // offered one. As for no reply, engage the ladder at once rather than dropping the point.
      if (puller != null && !store.hasTxs(txOffer.point())) {
        puller.escalate(txOffer.point());
      }
      return;
    }
    // HEDGE: with hedging armed, a pull still running after the hedge interval starts the race
    // beside it, and the pull stops before its next request once the closure landed elsewhere —
    // between requests no reply is owed, so the standing channel stays in step. Unarmed, no
    // control and no hedge: exactly the old pull.
    PullControl standingControl = null;
    if (puller != null) {
      // The offer is the peer's completeness signal — a deferred ladder stands down and
      // the pull happens HERE on the standing link (it cannot hit the error-kill).
      puller.closureOffered(txOffer.point());
      if (puller.hedge().enabled()) {
        DemoPoint offered = txOffer.point();
        standingControl = new PullControl(() -> store.hasTxs(offered));
        puller.hedgeStandingPull(offered);
      }
    }
    final PullControl control = standingControl;
    // WP4: the same complete-closure pull as the BlockOffer path (the old path fetched at
    // most the first 64 txs and stored a possibly-PARTIAL list — a silent truncation for
    // bigger EBs).
    //
    // N-TXS: capped at the in-window reply bound whenever there IS a ladder to hand
    // the remainder to. This thread also drains the Votes items, and a vote is worth
    // nothing outside its ~4s window, so the standing link gets ONE window-sized attempt
    // and everything past it belongs to the throwaway ladder below. A puller-less caller
    // (deep catch-up / loopback) has no ladder and no vote window, so it keeps the full
    // per-reply deadline: budgeting it would only lose closures.
    final DemoLeiosFetch.Block offeredEb = eb;
    ClosurePullTimers.Pull offerPull =
        ClosurePullTimers.begin(
            ClosurePullTimers.PATH_OFFER,
            ClosurePullTimers.NO_RUNG,
            activity != null ? activity.peerLabel : fetch.mux().peerLabel(),
            txOffer.point());
    boolean heldBeforePull = offerPull != null && store.hasTxs(txOffer.point());
    if (offerPull != null) {
      offerPull.connection(
          ClosurePullTimers.Conn.STANDING,
          activity != null ? (System.nanoTime() - activity.createdNanos) / 1_000_000L : -1,
          0);
    }
    int pulled =
        ClosurePullTimers.within(
            offerPull,
            () ->
                pullClosure(
                    fetch,
                    txOffer.point(),
                    offeredEb,
                    store,
                    replyTimeoutNanos,
                    puller != null ? puller.inWindowReplyNanos() : NO_PULL_BUDGET_NANOS,
                    wire,
                    control));
    boolean stoppedForRace = control != null && control.stopped;
    if (offerPull != null) {
      offerPull.verified(pulled);
      ClosurePullTimers.finish(
          offerPull,
          heldBeforePull
              ? ClosureFetchOutcome.ALREADY_HELD
              : stoppedForRace
                  ? ClosureFetchOutcome.RACE_ABANDONED
                  : store.hasTxs(txOffer.point())
                      ? ClosureFetchOutcome.SERVED
                      : ClosureFetchOutcome.CLOSURE_INCOMPLETE);
    }
    tally.verifiedTxs += pulled;
    if (puller != null && store.hasTxs(txOffer.point())) {
      puller.standingPullHeld(txOffer.point()); // a waiting hedge stands down
    }
    if (pulled > 0 && !stoppedForRace && store.hasTxs(txOffer.point())) {
      tally.txBatches++;
      if (puller != null) {
        // Vote-ledger accounting: THIS standing on-offer pull completed the closure —
        // the OFFER acquisition path (routed through the puller's single listener).
        ClosureDeferProbe.noteAcquired(txOffer.point(), LeiosClosurePuller.PATH_OFFER);
        puller.listener().closureAcquired(txOffer.point(), LeiosClosurePuller.PATH_OFFER);
      }
    }
    if (puller != null && !store.hasTxs(txOffer.point())) {
      // The peer offered but the standing pull still came up short (partial replies, a
      // WP15 reply timeout, or the N-TXS budget) — salvage on throwaway connections, no
      // defer. This is the half of the acquisition that is now OFF the notify thread.
      puller.escalate(txOffer.point());
    }
  }

  /**
   * Pull the entire tx closure of {@code eb} (addressed by {@code point}) via {@code
   * MsgLeiosBlockTxsRequest}, hash-verifying every returned body against its EB reference, and
   * deposit the COMPLETE closure via {@link LeiosRelayStore#putTxs} (the fold/serve/persist
   * populate point). Missing txs are re-requested (the still-missing subset only) for up to {@link
   * #MAX_CLOSURE_ATTEMPTS} rounds; each request stays under {@link #MAX_REQUEST_BYTES} of
   * referenced tx bytes (the upstream per-request cap), with at least one tx per request. Replies
   * are paired with the requested indices ascending (the upstream streaming order); a mispaired or
   * corrupt body simply fails its hash check and stays missing. A closure the store already holds
   * is skipped. Returns the number of newly hash-verified bodies; an incomplete closure deposits
   * nothing (partial lists must never reach {@code putTxs} — its list is by reference order).
   */
  static int pullClosure(
      MuxChannel fetch, DemoPoint point, DemoLeiosFetch.Block eb, LeiosRelayStore store) {
    return pullClosure(fetch, point, eb, store, TARGETED_REPLY_TIMEOUT_NANOS);
  }

  /** As above with an explicit reply deadline (WP15 — see {@code followInto}). */
  static int pullClosure(
      MuxChannel fetch,
      DemoPoint point,
      DemoLeiosFetch.Block eb,
      LeiosRelayStore store,
      long replyTimeoutNanos) {
    return pullClosure(fetch, point, eb, store, replyTimeoutNanos, NO_PULL_BUDGET_NANOS);
  }

  /**
   * As above with a TOTAL wall-clock budget across every round and batch of the pull ({@link
   * #NO_PULL_BUDGET_NANOS} = unbounded, which is byte-for-byte the pre-budget behaviour).
   *
   * <p>Each reply waits {@code min(replyTimeoutNanos, whatever is left of the budget)}, and a pull
   * that runs out between batches stops there. A budget-stopped pull is exactly a timed-out one:
   * nothing is deposited (a partial closure must never reach {@code putTxs}), the caller sees the
   * closure still absent, and the salvage path it already had takes over. See {@link
   * #STANDING_OFFER_PULL_BUDGET_NANOS} for why the standing on-offer pull needs this and a
   * per-reply deadline does not suffice.
   */
  static int pullClosure(
      MuxChannel fetch,
      DemoPoint point,
      DemoLeiosFetch.Block eb,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      long budgetNanos) {
    return pullClosure(fetch, point, eb, store, replyTimeoutNanos, budgetNanos, WireGeneration.W36);
  }

  /** As above, speaking {@code wire}'s LeiosFetch table. */
  static int pullClosure(
      MuxChannel fetch,
      DemoPoint point,
      DemoLeiosFetch.Block eb,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      long budgetNanos,
      WireGeneration wire) {
    return pullClosure(fetch, point, eb, store, replyTimeoutNanos, budgetNanos, wire, null);
  }

  /**
   * Lets a caller that keeps the channel after the pull (a reused intake link, {@link
   * LeiosFetchLinks}) stop between requests and learn whether a request was left unanswered.
   * Confined to the pulling thread; {@code stop} may be read from it at any time.
   */
  static final class PullControl {
    /** Checked before each request goes out; true ends the pull there, channel in sync. */
    final java.util.function.BooleanSupplier stop;

    /**
     * Requests that went out and whose reply was not read. Upstream answers every valid request, in
     * order, or drops the connection, so a kept channel is in step again exactly when this many
     * reply items have been read off it ({@link LeiosFetchLinks}).
     */
    int owedReplies;

    /** The pull ended because {@link #stop} said so. */
    boolean stopped;

    PullControl(java.util.function.BooleanSupplier stop) {
      this.stop = java.util.Objects.requireNonNull(stop, "stop");
    }
  }

  /** As above; {@code control} (nullable) is {@link PullControl}. Null is the method above. */
  static int pullClosure(
      MuxChannel fetch,
      DemoPoint point,
      DemoLeiosFetch.Block eb,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      long budgetNanos,
      WireGeneration wire,
      PullControl control) {
    return pullClosureGated(fetch, point, eb, store, replyTimeoutNanos, budgetNanos, wire, control)
        .verified();
  }

  /**
   * A closure pull's result: the newly hash-verified bodies, and whether BF-5 admission stopped it
   * before a request went out (nothing asked of the peer, so not the peer's miss).
   */
  private record ClosurePull(int verified, boolean deferred) {}

  /**
   * BF-5: the closure pull under {@code store}'s {@link LeiosFetchAdmission}. The pull holds one
   * copy of the closure for all its rounds and batches; a second attempt for the same closure
   * waits — until this copy ends, until it stalls past the hedge time (then at most one hedge), or
   * until the closure lands — instead of pulling the same bytes concurrently. Each batch reserves
   * its referenced bytes under the node-wide budget. Admission off is the pre-BF-5 pull exactly.
   */
  private static ClosurePull pullClosureGated(
      MuxChannel fetch,
      DemoPoint point,
      DemoLeiosFetch.Block eb,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      long budgetNanos,
      WireGeneration wire,
      PullControl control) {
    LeiosFetchAdmission admission = store.fetchAdmission();
    if (!admission.enabled() || eb.references().isEmpty() || store.hasTxs(point)) {
      // Off, or nothing will be requested (ZD48 settle / already held): no copy is needed.
      return pullClosureAdmitted(
          fetch, point, eb, store, replyTimeoutNanos, budgetNanos, wire, control, null);
    }
    java.util.function.BooleanSupplier stop =
        control != null ? control.stop : LeiosFetchAdmission.interrupted();
    LeiosFetchAdmission.Copy copy =
        admission.enter(
            LeiosFetchAdmission.Kind.CLOSURE,
            point,
            admission.deadlineAfter(Math.min(replyTimeoutNanos, budgetNanos)),
            () -> store.hasTxs(point),
            stop);
    if (copy == null) {
      if (stop.getAsBoolean()) {
        // The caller stopped this pull (race lost, closure landed, shutdown): as before BF-5,
        // that is a stopped pull, not a deferral.
        if (control != null) {
          control.stopped = true; // nothing sent: a kept channel stays in step
        }
        return new ClosurePull(0, false);
      }
      return new ClosurePull(0, !store.hasTxs(point));
    }
    try (copy) {
      return pullClosureAdmitted(
          fetch, point, eb, store, replyTimeoutNanos, budgetNanos, wire, control, copy);
    }
  }

  /** The pull itself; {@code copy} is its BF-5 admission, {@code null} when ungated. */
  private static ClosurePull pullClosureAdmitted(
      MuxChannel fetch,
      DemoPoint point,
      DemoLeiosFetch.Block eb,
      LeiosRelayStore store,
      long replyTimeoutNanos,
      long budgetNanos,
      WireGeneration wire,
      PullControl control,
      LeiosFetchAdmission.Copy copy) {
    java.util.function.BooleanSupplier stop =
        control != null ? control.stop : LeiosFetchAdmission.interrupted();
    int n = eb.references().size();
    if (n == 0) {
      // ZD48: a hash-verified zero-reference EB. Upstream never acquires one (W36 sqlInsertEbBody
      // throws on an empty body, so AcquiredEbTxs is never emitted and the voter never acts;
      // w45 decodeLeiosEb rejects count < 1; w45 uses acquireEbBody ... emptyLeiosJobPool for a
      // body it will not use: "we must never offer this one onward"). So settle it as
      // done-with-nothing — stop the ladder re-arming — WITHOUT putTxs: it must not become
      // votable, offered, relayed, or reach the EB-tx observer.
      store.settleEmptyEb(point);
      return new ClosurePull(0, false);
    }
    if (store.hasTxs(point)) {
      return new ClosurePull(0, false); // the closure is already complete: never re-request
    }
    byte[][] bodies = new byte[n][];
    int missing = n;
    int verified = 0;
    // PULL PROFILE (measurement only). CLOSURE_INCOMPLETE lumps two causes that need opposite
    // fixes: a peer that replied with FEWER bodies than asked, and a peer that went silent until
    // the 10s deadline. The vote window is only 4s wide ([announce+3, +7]), so one timeout burns
    // it outright while a short reply may still finish in time. The counters below tell them apart.
    long pullStartNanos = System.nanoTime();
    int rounds = 0;
    int requested = 0;
    boolean timedOut = false;
    int batchSeq = 0; // which request on this channel failed: the FIRST, or the Nth?
    for (int attempt = 0; attempt < MAX_CLOSURE_ATTEMPTS && missing > 0; attempt++) {
      // The still-missing indices, batched under the per-request byte budget — a packed
      // array, so neither the want list nor the batches box an Integer per transaction.
      int[] want = new int[missing];
      int w = 0;
      for (int idx = 0; idx < n; idx++) {
        if (bodies[idx] == null) {
          want[w++] = idx;
        }
      }
      if (w != want.length) {
        want = java.util.Arrays.copyOf(want, w);
      }
      rounds++;
      for (int[] batch : byteBudgetBatches(want, eb)) {
        // N-TXS: the TOTAL budget, checked between batches. WP15's per-reply deadline bounds one
        // reply; this bounds the whole pull, which is what a caller on the vote-critical standing
        // thread needs (MAX_CLOSURE_ATTEMPTS rounds x N batches x the deadline, otherwise).
        long budgetLeftNanos = budgetNanos - (System.nanoTime() - pullStartNanos);
        if (budgetLeftNanos <= 0) {
          timedOut = true;
          LOG.log(
              System.Logger.Level.WARNING,
              "🌿 LeiosFetch: closure pull for "
                  + point
                  + " spent its "
                  + (budgetNanos / 1_000_000)
                  + "ms standing budget with "
                  + (n - verified)
                  + " of "
                  + n
                  + " txs missing — skipping, the ladder salvages it off this thread");
          logPullProfile(point, n, requested, verified, rounds, pullStartNanos, true);
          // incomplete — nothing deposited; the vote drain resumes at once
          return new ClosurePull(verified, false);
        }
        if (control != null && control.stop.getAsBoolean()) {
          // The caller no longer needs this closure (another source won, or it landed). No
          // request is outstanding here, so a kept channel stays in step.
          control.stopped = true;
          logPullProfile(point, n, requested, verified, rounds, pullStartNanos, false);
          return new ClosurePull(verified, false);
        }
        long batchBytes = 0;
        for (int idx : batch) {
          batchBytes += eb.references().get(idx).txSize();
        }
        if (copy != null) {
          // BF-5: reserve this batch's referenced bytes under the node-wide budget.
          if (!copy.request(
              batchBytes,
              store.fetchAdmission().deadlineAfter(Math.min(replyTimeoutNanos, budgetLeftNanos)),
              stop)) {
            logPullProfile(point, n, requested, verified, rounds, pullStartNanos, false);
            boolean stopped = stop.getAsBoolean();
            if (stopped && control != null) {
              control.stopped = true; // nothing sent: a kept channel stays in step
            }
            return new ClosurePull(verified, !stopped && !store.hasTxs(point));
          }
          if (control != null && control.stop.getAsBoolean()) {
            control.stopped = true; // stopped while waiting for budget: nothing sent, in step
            logPullProfile(point, n, requested, verified, rounds, pullStartNanos, false);
            return new ClosurePull(verified, false);
          }
        }
        requested += batch.length;
        batchSeq++;
        long batchStartNanos = System.nanoTime();
        // R3-S3-012: compute once — reused below to match the reply against this request.
        java.util.List<DemoLeiosFetch.ChunkBitmap> sent = DemoLeiosFetch.selectIndices(batch, wire);
        fetch.send(new DemoLeiosFetch.BlockTxsRequest(point, sent).encode(wire));
        byte[] replyItem;
        try {
          // WP15: BOUNDED — a w27+ responder sends NO reply for a closure it does not hold (#126
          // skip semantics); an unbounded wait here wedged the whole standing follow loop (live:
          // one fetch round per reconnect, then AWAIT until the peer reset — votes froze).
          replyItem = fetch.receiveItem(Math.min(replyTimeoutNanos, budgetLeftNanos));
        } catch (com.zw3rk.bean.network.mux.MuxException timedOutOrClosed) {
          timedOut = true;
          if (control != null) {
            control.owedReplies++; // the reply may still arrive on a kept channel
          }
          traceRequest(fetch, point, batch.length, batchBytes, batchStartNanos, false);
          logCloseShape(
              fetch,
              point,
              n,
              batch.length,
              batchBytes,
              batchSeq,
              verified,
              batchStartNanos,
              timedOutOrClosed);
          LOG.log(
              System.Logger.Level.WARNING,
              "🌿 LeiosFetch: no closure reply for "
                  + point
                  + " ("
                  + timedOutOrClosed.getMessage()
                  + ") — this pull ends with nothing deposited (the EB is neither voted on nor"
                  + " applied until its whole closure is held); other sources may still serve it");
          logPullProfile(point, n, requested, verified, rounds, pullStartNanos, true);
          // incomplete — nothing deposited; the loop moves on (never a wedge)
          return new ClosurePull(verified, false);
        }
        traceRequest(fetch, point, batch.length, batchBytes, batchStartNanos, true);
        ClosurePullTimers.Pull pull = ClosurePullTimers.current();
        if (pull != null) {
          pull.received(replyItem.length);
        }
        if (copy != null) {
          copy.replied();
          if (store.hasTxs(point)) {
            // BF-5: a hedge (or another path) completed the closure while this reply was in
            // flight. The reply is read, so the channel stays in step, but it is neither decoded
            // nor hashed: the datum is held, and its bytes can only be redundant.
            store.fetchAdmission().redundantDiscarded();
            logPullProfile(point, n, requested, verified, rounds, pullStartNanos, false);
            return new ClosurePull(verified, false);
          }
        }
        // WS81: decoding and hashing the reply is the check of the peer's bodies (checkBody).
        if (!(checkBody(point, () -> decodeFetchReply(replyItem, wire))
            instanceof DemoLeiosFetch.BlockTxs reply)) {
          // the peer broke the protocol shape — bail out, never wedge
          return new ClosurePull(verified, false);
        }
        if ((wire == WireGeneration.W42 || wire.atLeast(WireGeneration.W49))
            && reply.shape() == DemoLeiosFetch.BlockTxsShape.TAG_PIN) {
          // Tag pin (840e789b; the only W49 shape, leiosFetch.cddl at b7e5a9447): the reply does
          // not echo the request. Bean sends one request and waits, so this batch is the head of
          // the outstanding-request FIFO. A count other than the requested bit count applies
          // nothing. W49 fell to the echo branch below before (w49devnet run 20261204-210633):
          // no bitmaps to pair with, so every closure pull came back CLOSURE_INCOMPLETE.
          store.replyShapes().observe(fetch.mux().peerLabel(), reply.shape());
          int pendingBefore = ClosureCommitment.pending(batch, reply.txs().size(), bodies);
          int accepted =
              checkBody(
                  point,
                  () -> {
                    if (wire.atLeast(WireGeneration.W41)) {
                      verifyBatchByteSize(point, batch, reply.txs(), eb.references());
                    }
                    return acceptW42Closure(batch, reply.txs(), eb.references(), bodies);
                  });
          // BF-3: a pending body that does not hash to its reference rejects the reply whole.
          ClosureCommitment.judge(
              fetch.mux().peerLabel(),
              point,
              batch,
              pendingBefore,
              accepted,
              reply.txs(),
              eb.references(),
              bodies,
              store);
          if (accepted < 0) {
            LOG.log(
                System.Logger.Level.WARNING,
                "🌿 LeiosFetch: "
                    + wire
                    + " closure reply for "
                    + point
                    + " carries "
                    + reply.txs().size()
                    + " txs; the head outstanding request asked for "
                    + batch.length
                    + ". Not applied");
            return new ClosurePull(verified, false);
          }
          verified += accepted;
          missing -= accepted;
        } else if (wire == WireGeneration.W42) {
          // Published binary (be822b1f :322-328). The echoed point and bitmaps are checked
          // against this outstanding request (be822b1f's client discarded them; bean does not).
          store
              .replyShapes()
              .observe(fetch.mux().peerLabel(), DemoLeiosFetch.BlockTxsShape.PUBLISHED);
          // An accepted reply echoes this request's bitmaps, so it pairs with `batch` (ascending,
          // like the decoded bitmaps); any other echo returns -1 and is not judged.
          int pendingBefore = ClosureCommitment.pending(batch, reply.txs().size(), bodies);
          int accepted =
              checkBody(
                  point,
                  () -> {
                    if (wire.atLeast(WireGeneration.W41)
                        && point.equals(reply.point())
                        && sent.equals(reply.bitmaps())
                        && reply.shape() == DemoLeiosFetch.BlockTxsShape.PUBLISHED) {
                      // R3-S3-012: decode the bitmaps once — shared by the size check and
                      // the accept below.
                      int[] replyIndices = DemoLeiosFetch.selectedIndicesArray(reply.bitmaps());
                      verifyBatchByteSize(point, replyIndices, reply.txs(), eb.references());
                      return acceptPublishedClosureIndices(
                          point, sent, replyIndices, reply, eb.references(), bodies);
                    }
                    return acceptPublishedClosure(point, sent, reply, eb.references(), bodies);
                  });
          ClosureCommitment.judge(
              fetch.mux().peerLabel(),
              point,
              batch,
              pendingBefore,
              accepted,
              reply.txs(),
              eb.references(),
              bodies,
              store);
          if (accepted < 0) {
            LOG.log(
                System.Logger.Level.WARNING,
                "🌿 LeiosFetch: published MsgLeiosBlockTxs for "
                    + point
                    + " echoed "
                    + reply.point()
                    + " and bitmaps that are not the outstanding request. Not applied");
            return new ClosurePull(verified, false);
          }
          verified += accepted;
          missing -= accepted;
        } else {
          // Pair the returned bodies with the indices the reply's bitmaps select, ascending — the
          // upstream server streams them in that order (popLeftmostOffset ascending). Verify each
          // by hash; a pending body that fails it rejects the reply whole (ClosureCommitment).
          int[] replyIndices =
              checkBody(point, () -> DemoLeiosFetch.selectedIndicesArray(reply.bitmaps()));
          if (wire.atLeast(WireGeneration.W41)) {
            // AD109: no equality guard here; verifyBatchByteSize counts/gates a count mismatch.
            verifyBatchByteSize(point, replyIndices, reply.txs(), eb.references());
          }
          int pendingBefore = ClosureCommitment.pending(replyIndices, reply.txs().size(), bodies);
          int accepted = 0;
          int pairs = Math.min(replyIndices.length, reply.txs().size());
          for (int k = 0; k < pairs; k++) {
            int idx = replyIndices[k];
            byte[] tx = reply.txs().get(k);
            if (idx >= 0
                && idx < n
                && bodies[idx] == null
                && Arrays.equals(
                    checkBody(point, () -> Blake2b.hash256(tx)),
                    eb.references().get(idx).txHash())) {
              bodies[idx] = tx;
              accepted++;
            }
          }
          ClosureCommitment.judge(
              fetch.mux().peerLabel(),
              point,
              replyIndices,
              pendingBefore,
              accepted,
              reply.txs(),
              eb.references(),
              bodies,
              store);
          verified += accepted;
          missing -= accepted;
        }
      }
    }
    // Re-check on the way out, not only on the way in: since 2026-09-03 the in-window ladder
    // RACES several sources for the same point, so a peer that lost the race by microseconds can
    // still arrive here with a complete closure. Depositing it again would re-append a redundant
    // BlockTxsOffer and re-fire the #193 persist for bytes the store already holds.
    if (missing == 0 && !store.hasTxs(point)) {
      // `bodies` is freshly filled here from this pull's decoded replies, which nothing else
      // retains — hand it over without re-cloning every body.
      store.putTxsOwned(point, bodies);
      VotePathTimers held = VotePathTimers.active();
      if (held != null) {
        held.fetchHeld(point.ebHash()); // the last byte is held: the end of the fetch phase
      }
    }
    logPullProfile(point, n, requested, verified, rounds, pullStartNanos, timedOut);
    return new ClosurePull(verified, false);
  }

  /**
   * rc-2026w41 ({@code checkJobSize}, {@code LeiosDemoLogic.hs:1357-1367,1452-1464}): the fetched
   * closure's actual serialized byte total must equal the byte total the EB's references committed
   * to. A body that understates {@code txSize} passes {@link #checkW41Body} while delivering
   * differently-sized transactions, so the check runs here, per batch, before the bodies are
   * accepted.
   *
   * @throws EbBodyRejected when the totals differ
   */
  static void verifyBatchByteSize(
      DemoPoint point,
      java.util.List<Integer> indices,
      java.util.List<byte[]> txs,
      java.util.List<DemoLeiosFetch.TxRef> refs) {
    int[] packed = new int[indices.size()];
    for (int k = 0; k < packed.length; k++) {
      packed[k] = indices.get(k);
    }
    verifyBatchByteSize(point, packed, txs, refs);
  }

  /**
   * {@link #verifyBatchByteSize(DemoPoint, java.util.List, java.util.List, java.util.List)} over a
   * packed index array: the pull loop's bitmap decode is shared with the accept below, so neither
   * boxes an {@link Integer} per transaction.
   */
  static void verifyBatchByteSize(
      DemoPoint point,
      int[] indices,
      java.util.List<byte[]> txs,
      java.util.List<DemoLeiosFetch.TxRef> refs) {
    if (txs.size() != indices.length) {
      // AD109 (COUNT_FIRST): upstream convicts on a closure reply whose tx count differs from the
      // selected-index count (LeiosDemoLogic.hs:847-848). Counted always; rejected only when
      // -Dcardano.bean.leios.closure-count.enforce is set. Default-off: the reply is admitted
      // exactly as before (the byte check is skipped and the accept pairs the common prefix).
      CLOSURE_COUNT_DISAGREEMENTS.increment();
      if (closureCountEnforce()) {
        throw w41BodyRejected(
            point,
            "MsgLeiosBlockTxs length mismatch: "
                + txs.size()
                + " txs for "
                + indices.length
                + " selected indices");
      }
      return;
    }
    long actualBytes = 0;
    long committedBytes = 0;
    for (int k = 0; k < indices.length; k++) {
      int idx = indices[k];
      if (idx >= 0 && idx < refs.size()) {
        actualBytes += txs.get(k).length;
        committedBytes += refs.get(idx).txSize();
      }
    }
    if (actualBytes != committedBytes) {
      throw w41BodyRejected(
          point,
          "MsgLeiosBlockTxs byte-size mismatch: actual "
              + actualBytes
              + " != committed "
              + committedBytes);
    }
  }

  /**
   * Pair a W42 {@code MsgLeiosBlockTxs} with the head outstanding request. The reply has no
   * bitmaps, so position {@code k} is reference {@code requested.get(k)}. Each body is accepted
   * only when its Blake2b-256 equals that reference's hash (the inner bytes, which is what {@code
   * #6.24} wraps). A reply whose count is not the request's count matches nothing and returns
   * {@code -1} without writing {@code bodies}.
   */
  static int acceptW42Closure(
      java.util.List<Integer> requested,
      java.util.List<byte[]> txs,
      java.util.List<DemoLeiosFetch.TxRef> refs,
      byte[][] bodies) {
    int[] packed = new int[requested.size()];
    for (int k = 0; k < packed.length; k++) {
      packed[k] = requested.get(k);
    }
    return acceptW42Closure(packed, txs, refs, bodies);
  }

  /**
   * {@link #acceptW42Closure(java.util.List, java.util.List, java.util.List, byte[][])} over a
   * packed index array — no per-index boxing on the pull path.
   */
  static int acceptW42Closure(
      int[] requested,
      java.util.List<byte[]> txs,
      java.util.List<DemoLeiosFetch.TxRef> refs,
      byte[][] bodies) {
    if (txs.size() != requested.length) {
      return -1;
    }
    int accepted = 0;
    int n = bodies.length;
    for (int k = 0; k < requested.length; k++) {
      int idx = requested[k];
      byte[] tx = txs.get(k);
      if (idx >= 0
          && idx < n
          && bodies[idx] == null
          && Arrays.equals(Blake2b.hash256(tx), refs.get(idx).txHash())) {
        bodies[idx] = tx;
        accepted++;
      }
    }
    return accepted;
  }

  /**
   * Apply a published-binary {@code MsgLeiosBlockTxs} only when its echoed point and bitmaps are
   * the outstanding request. A mismatch returns {@code -1} and writes nothing. When they match,
   * each body is accepted only when its Blake2b-256 equals that reference's hash, as on W41. The
   * codec has already required the tx count to equal the bitmap popcount ({@code be822b1f} {@code
   * LeiosDemoOnlyTestFetch.hs:378-385}).
   */
  static int acceptPublishedClosure(
      DemoPoint requestedPoint,
      java.util.List<DemoLeiosFetch.ChunkBitmap> requestedBitmaps,
      DemoLeiosFetch.BlockTxs reply,
      java.util.List<DemoLeiosFetch.TxRef> refs,
      byte[][] bodies) {
    if (reply.shape() != DemoLeiosFetch.BlockTxsShape.PUBLISHED
        || requestedPoint == null
        || !requestedPoint.equals(reply.point())
        || !requestedBitmaps.equals(reply.bitmaps())) {
      return -1;
    }
    return acceptPublishedClosureIndices(
        requestedPoint,
        requestedBitmaps,
        DemoLeiosFetch.selectedIndicesArray(reply.bitmaps()),
        reply,
        refs,
        bodies);
  }

  /**
   * R3-S3-012: {@link #acceptPublishedClosure} with the reply's bitmaps already decoded to indices
   * — the pull loop decodes once and shares the list with the byte-size check.
   */
  static int acceptPublishedClosureIndices(
      DemoPoint requestedPoint,
      java.util.List<DemoLeiosFetch.ChunkBitmap> requestedBitmaps,
      java.util.List<Integer> replyIndices,
      DemoLeiosFetch.BlockTxs reply,
      java.util.List<DemoLeiosFetch.TxRef> refs,
      byte[][] bodies) {
    int[] packed = new int[replyIndices.size()];
    for (int k = 0; k < packed.length; k++) {
      packed[k] = replyIndices.get(k);
    }
    return acceptPublishedClosureIndices(
        requestedPoint, requestedBitmaps, packed, reply, refs, bodies);
  }

  /**
   * {@link #acceptPublishedClosureIndices(DemoPoint, java.util.List, java.util.List,
   * DemoLeiosFetch.BlockTxs, java.util.List, byte[][])} over a packed index array: the pull loop
   * decodes the reply bitmaps once and shares the array with the byte-size check above.
   */
  static int acceptPublishedClosureIndices(
      DemoPoint requestedPoint,
      java.util.List<DemoLeiosFetch.ChunkBitmap> requestedBitmaps,
      int[] replyIndices,
      DemoLeiosFetch.BlockTxs reply,
      java.util.List<DemoLeiosFetch.TxRef> refs,
      byte[][] bodies) {
    if (reply.shape() != DemoLeiosFetch.BlockTxsShape.PUBLISHED
        || requestedPoint == null
        || !requestedPoint.equals(reply.point())
        || !requestedBitmaps.equals(reply.bitmaps())) {
      return -1;
    }
    int accepted = 0;
    int n = bodies.length;
    int pairs = Math.min(replyIndices.length, reply.txs().size());
    for (int k = 0; k < pairs; k++) {
      int idx = replyIndices[k];
      byte[] tx = reply.txs().get(k);
      if (idx >= 0
          && idx < n
          && bodies[idx] == null
          && Arrays.equals(Blake2b.hash256(tx), refs.get(idx).txHash())) {
        bodies[idx] = tx;
        accepted++;
      }
    }
    return accepted;
  }

  /**
   * One line per closure pull: {@code 🔬 pull} with refs / requested / verified / rounds / elapsed
   * and whether a clock stopped it — either the per-reply deadline or, on the standing link, {@link
   * #STANDING_OFFER_PULL_BUDGET_NANOS} (the two are told apart by which WARNING the pull logged).
   *
   * <p><b>Why this exists.</b> {@code CLOSURE_INCOMPLETE} conflates a peer that answered SHORT with
   * a peer that went SILENT, and the two want opposite fixes. The vote window is 4s wide ({@code
   * [announce+3, +7]}) while {@link #TARGETED_REPLY_TIMEOUT_NANOS} is 10s, so a single silent peer
   * costs more than the whole window; a short reply may still finish inside it, since the retry
   * re-requests only what is still missing. Measured 2026-09-05: 36% of fetch outcomes were
   * CLOSURE_INCOMPLETE, cause unknown — this is what tells them apart.
   *
   * <p>Off by default behind {@code -Dcardano.bean.leios.pull.profile}.
   */
  private static void logPullProfile(
      DemoPoint point,
      int refs,
      int requested,
      int verified,
      int rounds,
      long startNanos,
      boolean timedOut) {
    if (!PULL_PROFILE) {
      return;
    }
    LOG.log(
        System.Logger.Level.INFO,
        "🔬 pull slot="
            + point.slot()
            + " refs="
            + refs
            + " requested="
            + requested
            + " verified="
            + verified
            + " missing="
            + (refs - verified)
            + " rounds="
            + rounds
            + " ms="
            + ((System.nanoTime() - startNanos) / 1_000_000)
            + " outcome="
            + (timedOut ? "TIMEOUT" : (verified == refs ? "COMPLETE" : "SHORT")));
  }

  /**
   * The request shape at the instant the peer closed the channel.
   *
   * <p><b>Why.</b> Measured 2026-09-05: 33% of closure pulls end in {@code mux channel 19 closed}
   * after a median of 18 ms — far too fast to be work, so it reads as a REJECTION rather than a
   * failure, and {@link #TARGETED_REPLY_TIMEOUT_NANOS} is never reached. Three candidates remain
   * and this line separates them:
   *
   * <ul>
   *   <li>a per-request <b>index-count or byte</b> limit we exceed → the close correlates with
   *       {@code idx} / {@code bytes}, and succeeds below some threshold;
   *   <li>a <b>protocol shape</b> the responder refuses outright → the close is independent of size
   *       and hits {@code seq=1} every time;
   *   <li>a <b>concurrency</b> cap → the close correlates with the peer, not the request, and
   *       clusters when sibling rungs hold the same {@code peer}.
   * </ul>
   *
   * <p>{@code seq} is which request on this channel failed — first or Nth — which is what tells a
   * refused-outright case from one that dies partway through a multi-batch closure.
   */
  private static void logCloseShape(
      MuxChannel fetch,
      DemoPoint point,
      int refs,
      int batchIdx,
      long batchBytes,
      int batchSeq,
      int verifiedSoFar,
      long batchStartNanos,
      RuntimeException cause) {
    if (!PULL_PROFILE) {
      return;
    }
    String peer;
    try {
      peer = fetch.mux().peerLabel();
    } catch (RuntimeException unavailable) {
      peer = "?"; // never let a diagnostic throw into the fetch path
    }
    LOG.log(
        System.Logger.Level.INFO,
        "🔬 close slot="
            + point.slot()
            + " peer="
            + peer
            + " refs="
            + refs
            + " idx="
            + batchIdx
            + " bytes="
            + batchBytes
            + " seq="
            + batchSeq
            + " verified="
            + verifiedSoFar
            + " ms="
            + ((System.nanoTime() - batchStartNanos) / 1_000_000)
            + " open="
            + fetch.isOpen()
            + " cause="
            + cause.getMessage());
  }

  /** Vote-path timers (default off): one sub-request of a closure pull finished. */
  private static void traceRequest(
      MuxChannel fetch, DemoPoint point, int txs, long bytes, long startNanos, boolean ok) {
    VotePathTimers t = VotePathTimers.active();
    if (t == null) {
      return;
    }
    String peer;
    try {
      peer = fetch.mux().peerLabel();
    } catch (RuntimeException unavailable) {
      peer = "?"; // a diagnostic never throws into the fetch path
    }
    t.fetchRequest(point.ebHash(), peer, txs, bytes, startNanos, ok);
  }

  /** {@code -Dcardano.bean.leios.pull.profile}: one 🔬 pull line per closure fetch. */
  private static final boolean PULL_PROFILE = Boolean.getBoolean("cardano.bean.leios.pull.profile");

  /**
   * Split {@code indices} (ascending) into request batches whose referenced tx bytes stay under
   * {@link #MAX_REQUEST_BYTES}, always taking at least one tx per batch (a single oversize tx still
   * gets its own request).
   */
  /**
   * Batch packed request indices under the per-request byte budget — the same grouping the boxed
   * list form produced, without boxing an {@link Integer} per transaction.
   */
  private static java.util.List<int[]> byteBudgetBatches(int[] indices, DemoLeiosFetch.Block eb) {
    java.util.List<int[]> batches = new java.util.ArrayList<>();
    int[] current = new int[Math.max(1, Math.min(indices.length, 64))];
    int count = 0;
    long bytes = 0;
    for (int idx : indices) {
      long size = eb.references().get(idx).txSize();
      if (count > 0 && bytes + size > MAX_REQUEST_BYTES) {
        batches.add(java.util.Arrays.copyOf(current, count));
        count = 0;
        bytes = 0;
      }
      if (count == current.length) {
        current = java.util.Arrays.copyOf(current, current.length * 2);
      }
      current[count++] = idx;
      bytes += size;
    }
    if (count > 0) {
      batches.add(java.util.Arrays.copyOf(current, count));
    }
    return batches;
  }
}
