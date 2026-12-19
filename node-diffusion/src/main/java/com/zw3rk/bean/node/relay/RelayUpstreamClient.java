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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAlive;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveRunner;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosServable;
import com.zw3rk.bean.network.protocols.relay.DiffusionTimeouts;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.node.DiffusionObserver;
import com.zw3rk.bean.node.DiffusionPath;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * The <b>producer side</b> of topology (i) (M58, W1d): the NAT'd bean producer DIALS its relay's
 * {@code --upstream-listen} port (NAT-clean outbound), proves it is genuinely this pool's producer
 * (signs the relay's {@link RelayAuth} challenge with its relay-auth key, presenting the
 * cold-signed {@link RelayAuthCert}), then SERVES its chain back ({@link N2nDuplex}) — the
 * serve-on-outbound inversion (ADR-0017): the dialer serves, the relay (accepter) follows.
 * Reconnects with backoff on a drop.
 *
 * <p>This is the producer-side mirror of a relay upstream listener: it runs in the full node (which
 * supplies the chain and neutral transaction endpoints), while the deployable relay depends only on
 * this published diffusion runtime. The relay-auth key + cert are minted offline by the relay
 * application's key-generation command (the pool cold key signs once, then stays offline).
 */
public final class RelayUpstreamClient {

  private static final System.Logger LOG = System.getLogger(RelayUpstreamClient.class.getName());

  private RelayUpstreamClient() {}

  private static final int CONNECT_TIMEOUT_MILLIS = DiffusionTimeouts.CONNECT_TIMEOUT_MILLIS;
  // Steady-state read backstop: the producer parks serving at the tip, so a silently-dead relay
  // (no FIN/RST) must still trip a reconnect. Generously above the relay's KeepAlive cadence (20
  // s). The sub-second prober below is the primary detector; this is the belt-and-suspenders floor.
  private static final int READ_TIMEOUT_MILLIS = Mux.DEFAULT_READ_TIMEOUT_MILLIS;
  private static final long DROP_POLL_MILLIS = 1_000;
  // #92: aggressive OS TCP keepalive on the (single, opaque) relay dial — idle 1 s, probe every 1
  // s,
  // drop after 2 unanswered (≈3 s), so a truly TCP-dead relay (mode A: the host vanished, no
  // FIN/RST) is reaped in seconds instead of SO_KEEPALIVE's ≈2 h. Producer-only opt-in; the OS knob
  // canNOT see an app-level black hole where the edge proxy still ACKs (mode B) — the app-level
  // KeepAlive prober below is that detector.
  private static final int AGGRESSIVE_KEEPALIVE_SECONDS = 1;
  // #92: producer→relay app-level liveness prober. The producer already ANSWERS the relay's probes
  // (the KeepAliveServer in N2nResponders); this is the reverse initiator — it PROBES the relay so
  // a
  // relay that app-level black-holes the backhaul (mode B, invisible to OS keepalive) is caught in
  // ~1–2 s. A sub-second deadline (a nearby relay answers in <100 ms, a 10x margin) + a 1 s
  // interval
  // mirror the relay-side #90 prober (RelayUpstreamListener). On ANY miss/exit the prober closes
  // the
  // mux, which trips serve()'s park loop below into a re-dial. The cookie is arbitrary (its own
  // sub-flow).
  // 2026-10-29 (live, magic-164): the strict 1 s deadline closed a HEALTHY link 11-19 times per 10
  // min. Once the link also carried EB bodies and ~2 MB closures, the relay's reply queued behind
  // bulk SDUs (and a 512 MB relay JVM pauses 1-2 s), so every late reply killed the mux ("ka.i
  // ...@1003ms,AWAIT" in all 9 producer-side LOCAL closes). The 1 s is now only the point at which
  // a reply counts as LATE (logged); the link is dropped only if it is also silent (no SDU on any
  // mini-protocol for SILENCE) or the reply is never produced (HARD). HARD stays just above the
  // observed 1.4-2.3 s late replies: a relay whose KeepAliveServer stops answering while the mux
  // stays up must be closed and redialled promptly rather than waited out. (HC13: the responder's
  // KeepAliveValidation bound is a per-hour rate, so this 1 s cadence never reaches it.)
  private static final long BACKHAUL_KEEPALIVE_DEADLINE_MILLIS = 1_000;
  private static final long BACKHAUL_KEEPALIVE_SILENCE_MILLIS = 5_000;
  private static final long BACKHAUL_KEEPALIVE_HARD_MILLIS = 6_000;
  private static final long BACKHAUL_KEEPALIVE_SLICE_MILLIS = 250;
  private static final long BACKHAUL_KEEPALIVE_INTERVAL_MILLIS = 1_000;
  private static final KeepAliveClient.Tolerance BACKHAUL_TOLERANCE =
      new KeepAliveClient.Tolerance(
          Duration.ofMillis(BACKHAUL_KEEPALIVE_DEADLINE_MILLIS),
          Duration.ofMillis(BACKHAUL_KEEPALIVE_SILENCE_MILLIS),
          Duration.ofMillis(BACKHAUL_KEEPALIVE_HARD_MILLIS),
          Duration.ofMillis(BACKHAUL_KEEPALIVE_SLICE_MILLIS));
  // Reconnect backoff grows from the configured base by doubling over consecutive sessions that
  // never came up, capped here; a session that came up resets it to the (short) base.
  private static final long MAX_RECONNECT_BACKOFF_MILLIS = 5_000;
  private static final int KEEP_ALIVE_COOKIE = 0x1234;

  // P3.2 (6.3): cadence of the relay-egress health heartbeat (📤), and the downtime past which a
  // sustained DOWN egress raises a named ALARM (so a dead egress — e.g. the P0.2 v1-cert reject —
  // is
  // a self-announcing log line, not a netstat hunt). Only emitted when a RelayEgressStatus is
  // wired.
  private static final long EGRESS_HEARTBEAT_MILLIS = 30_000;
  private static final long EGRESS_DOWN_ALARM_MILLIS = 60_000;

  /**
   * PLAN-RELAY-leios-carriage.md §5: serve our cast votes (mux 18, votes-only source) on each
   * authenticated {@code --relay} backhaul this producer dials. Default {@code false} — off, the
   * backhaul allow-list still admits mux 18 (A5, harmless: zero wire bytes), but no responder is
   * registered and no byte on the wire differs. Rollback: unset (or remove) the property and
   * restart the producer; the relay-side drain loop simply blocks on {@code RequestNext} again.
   */
  public static final String SERVE_LEIOS_VOTES_PROPERTY = "cardano.bean.leios.relay.serveVotes";

  /**
   * Default ON ({@code -Dcardano.bean.leios.relay.replayOnReconnect=false} disables): every backhaul
   * (re)connect re-offers our own recent announcements (with their body/closure offers) and own
   * vote batches, bounded, on the new session's LeiosNotify. The relay is our only path out, and a
   * session that dropped may have swallowed what was handed to it (EBs forged and votes cast in or
   * just before the gap never reached the network).
   */
  public static final String REPLAY_ON_RECONNECT_PROPERTY =
      "cardano.bean.leios.relay.replayOnReconnect";

  static boolean replayOnReconnect() {
    return !"false".equalsIgnoreCase(System.getProperty(REPLAY_ON_RECONNECT_PROPERTY));
  }

  /** N-PROMO: override for the promotion-wait failure bound (ms); see {@link #awaitPromotion}. */
  public static final String PROMOTION_TIMEOUT_PROPERTY =
      "cardano.bean.relay.promotionTimeoutMillis";

  private static final long DEFAULT_PROMOTION_TIMEOUT_MILLIS = 30_000;

  /**
   * Back-compat overload with no diffusion tracking (the egress serves through the bare reader, as
   * before A2). Prefer the overload accepting a {@link DiffusionObserver} so a relay pulling our
   * forged block is recorded.
   */
  public static void serve(
      String relayHost,
      int relayPort,
      long networkMagic,
      byte[] authSecret,
      RelayAuthCert cert,
      ChainReader chainToServe,
      N2nDuplex.TxSide transactions,
      BooleanSupplier running,
      long reconnectBackoffMillis) {
    serve(
        relayHost,
        relayPort,
        networkMagic,
        authSecret,
        cert,
        chainToServe,
        transactions,
        running,
        reconnectBackoffMillis,
        DiffusionObserver.NOOP);
  }

  /**
   * Connect to {@code relayHost:relayPort}, authenticate, serve {@code chainToServe} (and, when
   * present, diffuse through {@code transactions}), and reconnect on drop until {@code running}
   * goes false. Blocking — run on a virtual thread (one per relay).
   *
   * <p>A2: {@code diffusion} (default {@link DiffusionObserver#NOOP}) closes the measured #88 blind
   * spot — the served reader is wrapped in a {@link DiffusionPath#RELAY_EGRESS}-tagged {@link
   * LoggingChainReader}, so a relay rolling our forged header (announce) and pulling our block
   * (BlockFetch) populates the trailing {@code relay_announce_ms}/{@code relay_n_pulls} columns of
   * {@code forge-diffusion-<net>.csv}. Without this a relay-only forge logged {@code
   * announce=blank,n_pulls=0} while the block LANDED. The wrap is a transparent decorator (the
   * relay follows identically); it is built once and reused across reconnects.
   */
  public static void serve(
      String relayHost,
      int relayPort,
      long networkMagic,
      byte[] authSecret,
      RelayAuthCert cert,
      ChainReader chainToServe,
      N2nDuplex.TxSide transactions,
      BooleanSupplier running,
      long reconnectBackoffMillis,
      DiffusionObserver diffusion) {
    // Back-compat: no relay-egress health status wired ⇒ no 📤 heartbeats (tests / legacy callers).
    serve(
        relayHost,
        relayPort,
        networkMagic,
        authSecret,
        cert,
        chainToServe,
        transactions,
        running,
        reconnectBackoffMillis,
        diffusion,
        null);
  }

  /**
   * As the diffusion-observer overload above, but with P3.2 (6.3) relay-egress health wired: {@code
   * status} (nullable) is the shared {@link RelayEgressStatus} the serve loop updates — UP on a
   * live session, the served tip as it advances, DOWN on drop — and off which a 📤 heartbeat is
   * emitted every {@value #EGRESS_HEARTBEAT_MILLIS} ms (with a named ALARM once the egress has been
   * DOWN longer than {@value #EGRESS_DOWN_ALARM_MILLIS} ms). A {@code null} status keeps the legacy
   * behaviour exactly (no status tracking, no heartbeat).
   */
  public static void serve(
      String relayHost,
      int relayPort,
      long networkMagic,
      byte[] authSecret,
      RelayAuthCert cert,
      ChainReader chainToServe,
      N2nDuplex.TxSide transactions,
      BooleanSupplier running,
      long reconnectBackoffMillis,
      DiffusionObserver diffusion,
      RelayEgressStatus status) {
    // Back-compat: no block-push source wired ⇒ no SW-2 push (legacy callers / tests).
    serve(
        new ServeSpec(
            relayHost,
            relayPort,
            networkMagic,
            authSecret,
            cert,
            chainToServe,
            transactions,
            running,
            reconnectBackoffMillis,
            diffusion,
            status,
            null,
            null));
  }

  /**
   * Parameter object for {@link #serve(ServeSpec)}. It replaces a 12-parameter positional signature
   * (TEL-1 in the 2026-08-23 code-quality review), where the shorter overloads above each
   * telescoped into the next by appending one more default. The overloads now build this record
   * with their defaults and delegate here; {@code serve} destructures the components back into
   * identically-named locals at the top of the method, so its body is byte-for-byte unchanged.
   *
   * @param leiosVotes PLAN-RELAY-leios-carriage.md §2.1.A/§A6: nullable supplier of the {@link
   *     LeiosServable} votes-only layer to serve (mux 18) on this authenticated duplex once
   *     connected. A {@link Supplier} (rather than the layer itself) because the producer's real
   *     Leios store is built well after the relay clients start; the serve loop re-reads it on
   *     every (re)connection AND, while a live link has no Leios responders yet, on every park-loop
   *     tick (E29), so a link dialed before the store existed starts serving once it does. {@code null}, or a supplier returning {@code null}, or {@link
   *     #SERVE_LEIOS_VOTES_PROPERTY} being off, all keep this link byte-for-byte as before.
   * @param eraIndex the live tip's era index, tagged onto every pushed tx so a peer past a fork
   *     accepts it (ZD106); {@code null} tags Conway
   */
  public record ServeSpec(
      String relayHost,
      int relayPort,
      long networkMagic,
      byte[] authSecret,
      RelayAuthCert cert,
      ChainReader chainToServe,
      N2nDuplex.TxSide transactions,
      BooleanSupplier running,
      long reconnectBackoffMillis,
      DiffusionObserver diffusion,
      RelayEgressStatus status,
      RelayBlockPushClient.BlockSource pushSource,
      Supplier<LeiosServable> leiosVotes,
      IntSupplier eraIndex) {

    /**
     * As the canonical constructor with no era supplier: txs are tagged {@link
     * TxSubmission2#CONWAY_ERA} (the pre-ZD106 behaviour).
     */
    public ServeSpec(
        String relayHost,
        int relayPort,
        long networkMagic,
        byte[] authSecret,
        RelayAuthCert cert,
        ChainReader chainToServe,
        N2nDuplex.TxSide transactions,
        BooleanSupplier running,
        long reconnectBackoffMillis,
        DiffusionObserver diffusion,
        RelayEgressStatus status,
        RelayBlockPushClient.BlockSource pushSource,
        Supplier<LeiosServable> leiosVotes) {
      this(
          relayHost,
          relayPort,
          networkMagic,
          authSecret,
          cert,
          chainToServe,
          transactions,
          running,
          reconnectBackoffMillis,
          diffusion,
          status,
          pushSource,
          leiosVotes,
          null);
    }

    /** The era tag for pushed txs: the supplied live-tip era, else Conway. */
    IntSupplier eraIndexOrConway() {
      return eraIndex != null ? eraIndex : () -> TxSubmission2.CONWAY_ERA;
    }
  }

  /**
   * As the egress-status overload above, plus the SW-2 (#172) trusted forge-time block PUSH: when
   * {@code pushSource} is non-null AND the {@code bean.relay.blockPush} flag is on, a {@link
   * RelayBlockPushClient} runs on this <em>authenticated</em> duplex and pushes each forged block
   * to the relay the instant it is forged — cutting the producer→relay first hop from a
   * RollForward-announce + BlockFetch pull to ~one-way. The push rides the same one opaque anycast
   * connection (no fleet knowledge), and the relay's pull follow stays the correctness backstop. A
   * {@code null} source (or the flag off) keeps the pure pull behaviour byte-for-byte.
   */
  public static void serve(ServeSpec spec) {
    serve(spec, WireGeneration.W36);
  }

  /**
   * As {@link #serve(ServeSpec)}, speaking {@code leiosWire} on the flag-gated Leios responders.
   * {@link WireGeneration#W36} is that method.
   */
  public static void serve(ServeSpec spec, WireGeneration leiosWire) {
    java.util.Objects.requireNonNull(leiosWire, "leiosWire");
    var relayHost = spec.relayHost();
    var relayPort = spec.relayPort();
    var networkMagic = spec.networkMagic();
    var authSecret = spec.authSecret();
    var cert = spec.cert();
    var chainToServe = spec.chainToServe();
    var transactions = spec.transactions();
    var running = spec.running();
    var reconnectBackoffMillis = spec.reconnectBackoffMillis();
    var diffusion = spec.diffusion();
    var status = spec.status();
    var pushSource = spec.pushSource();
    var leiosVotes = spec.leiosVotes();

    // A2: wrap the served reader so the relay egress feeds RELAY_EGRESS announce/pull timings. NOOP
    // diffusion ⇒ the wrap is inert (no recording) but still transparent, so the legacy overload is
    // byte-for-byte unchanged behaviour.
    ChainReader served = egressReader(chainToServe, relayHost, relayPort, diffusion);
    long lastBeatNanos = System.nanoTime();
    int failedDials = 0;
    int violationCloses = 0;
    while (running.getAsBoolean()) {
      Mux mux = null;
      AutoCloseable leios = null;
      Thread pushWorker = null;
      AtomicReference<String> dropReason = new AtomicReference<>();
      long sessionStartNanos = System.nanoTime();
      boolean wasUp = false;
      boolean reasonRecorded = false;
      try {
        mux =
            Mux.connectTcp(
                relayHost,
                relayPort,
                CONNECT_TIMEOUT_MILLIS,
                READ_TIMEOUT_MILLIS,
                RelayUpstreamProtocols.PROTOCOLS,
                AGGRESSIVE_KEEPALIVE_SECONDS);
        // N-HS: initiatorOnly=false. This bearer runs the responder bundle below (the relay
        // follows our chain over it), so it is InitiatorAndResponderDiffusionMode.
        HandshakeResult handshake =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic, false);
        if (handshake instanceof HandshakeResult.Accepted) {
          // N-PROMO: watch for promotion evidence BEFORE the response goes out, so the relay's
          // first post-promotion SDU cannot slip past the watch.
          CompletableFuture<Integer> promoted =
              mux.firstIngressOutside(RelayUpstreamProtocols.PRE_AUTH_PROTOCOLS);
          // Prove we are the genuine producer for this pool: sign the relay's fresh challenge.
          RelayAuth.respond(
              mux.responderChannel(MiniProtocolId.RELAY_UPSTREAM_AUTH),
              authSecret,
              cert,
              networkMagic);
          // Responders first: serve our chain and consume the relay's txs. A responder only ever
          // answers, and the relay asks only after it has promoted, so these are safe before the
          // promotion is visible — and they must already run when it is, because the relay's
          // first post-promotion act is a KeepAlive probe with a 1 s deadline.
          N2nResponders.start(mux, served, transactions == null ? null : transactions.consumer());
          // PLAN-RELAY-leios-carriage.md §2.1.A/§A6: when a Leios layer is wired AND the flag is
          // on, also serve it on this SAME authenticated duplex. Which mini-protocols that covers
          // depends on the layer the supplier hands us: votesOnlyLayer() serves DemoLeiosNotify
          // (18) alone, while the full store also answers DemoLeiosFetch (19) — EB bodies — under
          // -Dcardano.bean.leios.relay.serveFull. Mux 19 IS admitted in
          // RelayUpstreamProtocols.PROTOCOLS as of the EB-carriage work; the older note here said
          // a fetch responder would be inert, which stopped being true then. Still off by default:
          // the property unset (or the supplier/layer null) keeps this link byte-for-byte.
          boolean serveLeios = leiosVotes != null && Boolean.getBoolean(SERVE_LEIOS_VOTES_PROPERTY);
          if (serveLeios) {
            LeiosServable layer = leiosVotes.get();
            if (layer != null) {
              leios = N2nResponders.startLeios(mux, layer, running, leiosWire, replayOnReconnect());
            }
          }
          // N-PROMO: every INITIATOR below sends first (MsgInit on 4, the KeepAlive probe on 8, a
          // pushed block). The relay kills the bearer on any of them until it has promoted, and
          // RelayAuth has no acknowledgement, so wait for the relay to speak on a post-auth id.
          awaitPromotion(promoted, relayHost, relayPort);
          // Push our mempool to the relay (initiator half of the diffusion bundle).
          N2nDuplex.startProvider(mux, transactions, spec.eraIndexOrConway());
          // #92: probe the relay ourselves so a silently black-holed backhaul (mode B — the edge
          // proxy still ACKs, so OS keepalive can't see it) is caught in ~1–2 s. On any miss/exit
          // the prober closes the mux, tripping the park loop below into a re-dial. This mirrors
          // the
          // relay-side #90 prober; belt-and-suspenders with READ_TIMEOUT_MILLIS.
          startBackhaulProber(mux, running, dropReason::set);
          // SW-2 (#172): when a push source is wired AND the flag is on, PUSH each forged block
          // down
          // this authenticated duplex the instant it forges, so the relay ingests it without a pull
          // round trip. Its own virtual thread; it returns on a drop (send/receive throws) and the
          // serve loop below re-dials, starting a fresh push client that resumes from the latest
          // forge. A missed ack closes the mux; the serve loop owns worker teardown.
          if (pushSource != null && RelayBlockPush.enabled()) {
            final Mux pushMux = mux;
            pushWorker =
                Thread.ofVirtual()
                    .name("producer-block-push")
                    // WS78: per-connection — an Error ends this connection; the loop below
                    // re-dials.
                    .uncaughtExceptionHandler(
                        PeerThreadFailures.endsConnection("producer-block-push", pushMux))
                    .start(
                        () ->
                            new RelayBlockPushClient(
                                    pushMux.channel(MiniProtocolId.RELAY_BLOCK_PUSH),
                                    pushSource,
                                    running,
                                    pushMux::close)
                                .run());
          }
          markUp(status, chainToServe);
          wasUp = true;
          LOG.log(
              System.Logger.Level.INFO,
              String.format(
                  "🔗 producer: connected to relay %s:%d — serving our chain",
                  relayHost, relayPort));
          // Park until the connection drops (the relay drives the follow + KeepAlive, and our
          // prober
          // reaps a stall), then reconnect.
          while (running.getAsBoolean() && !mux.isClosed()) {
            Thread.sleep(DROP_POLL_MILLIS);
            // E29: the producer dials this relay seconds after boot, but the Leios store is built
            // a minute or more later (see ProductionStage's leiosVoteLayerRef). A link dialed
            // before then saw a null layer above and, with no re-read, stayed Leios-silent for its
            // whole life (9 h on 2026-10-28: the relays' vote counters froze). Re-read the supplier
            // here and start the responders on this live link the moment the layer exists.
            if (serveLeios && leios == null && !mux.isClosed()) {
              LeiosServable late = leiosVotes.get();
              if (late != null) {
                leios =
                    N2nResponders.startLeios(mux, late, running, leiosWire, replayOnReconnect());
                LOG.log(
                    System.Logger.Level.INFO,
                    String.format(
                        "🌿 producer: Leios layer now built — serving votes on the live link to"
                            + " relay %s:%d",
                        relayHost, relayPort));
              }
            }
            markServed(status, chainToServe);
            lastBeatNanos = maybeHeartbeat(status, lastBeatNanos);
          }
          if (running.getAsBoolean()) {
            String why = dropReason.get();
            if (why == null) {
              why = "mux closed by the peer or the transport (see the mux terminated line)";
            }
            dropped(status, relayHost, relayPort, sessionStartNanos, why);
            reasonRecorded = true;
          }
        } else {
          // ZD229: a refused handshake (wrong magic, version mismatch) used to take no log path at
          // all; the loop redialed silently forever. Name it and let the backoff grow.
          dropped(
              status, relayHost, relayPort, sessionStartNanos, "handshake refused: " + handshake);
          reasonRecorded = true;
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        closeQuietly(mux);
        return;
      } catch (RuntimeException dropped) {
        // connect failed or the connection dropped — fall through to the backoff + reconnect
        dropped(status, relayHost, relayPort, sessionStartNanos, dropped.toString());
        reasonRecorded = true;
      } finally {
        closeLeiosQuietly(leios); // interrupt+join the Leios responders BEFORE the mux goes away
        closeQuietly(mux);
        stopPushWorker(pushWorker);
      }
      // The session ended (dropped, or the park loop exited): reflect DOWN and keep the heartbeat
      // beating through the downtime so a sustained-dead egress crosses into ALARM in the log.
      markSessionEnded(status, reasonRecorded);
      lastBeatNanos = maybeHeartbeat(status, lastBeatNanos);
      failedDials = wasUp ? 0 : failedDials + 1;
      boolean violation = mux != null && mux.closedOnViolation();
      violationCloses =
          nextViolationCloses(
              violationCloses, violation, (System.nanoTime() - sessionStartNanos) / 1_000_000L);
      long waitMillis =
          redialWaitMillis(
              violation, violationCloses, reconnectBackoffMillis, failedDials, jitter());
      if (violation) {
        VIOLATION_CLOSES.increment();
      }
      VIOLATION_BACKOFF_MS.put(relayHost + ":" + relayPort, violation ? waitMillis : 0L);
      LOG.log(
          violation ? System.Logger.Level.WARNING : System.Logger.Level.INFO,
          String.format(
              "producer: relay %s:%d redialling in %d ms (%s)",
              relayHost,
              relayPort,
              waitMillis,
              violation
                  ? "the link closed on a protocol violation, " + violationCloses + " in a row"
                  : "ordinary backoff, " + failedDials + " failed dial(s)"));
      if (!sleep(running, waitMillis)) {
        return; // interrupted during backoff
      }
      VIOLATION_BACKOFF_MS.put(relayHost + ":" + relayPort, 0L);
    }
  }

  /**
   * Log WARNING, at the moment of the drop, why the backhaul session ended, and record it on the
   * egress status. (Before, a prober-initiated close left no reason in the producer log at all.)
   */
  private static void dropped(
      RelayEgressStatus status, String host, int port, long sessionStartNanos, String reason) {
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "producer: relay %s:%d session dropped after %d ms: %s",
            host, port, (System.nanoTime() - sessionStartNanos) / 1_000_000L, reason));
    markDown(status, reason);
  }

  /** Fallback only: a drop reason already recorded on the status is not overwritten. */
  static void markSessionEnded(RelayEgressStatus status, boolean reasonRecorded) {
    if (!reasonRecorded) {
      markDown(status, "egress session ended");
    }
  }

  private static double jitter() {
    return ThreadLocalRandom.current().nextDouble();
  }

  /** Property: the longest wait after repeated violation closes, in ms (default 300000). */
  public static final String VIOLATION_BACKOFF_MAX_PROPERTY =
      "cardano.bean.relay.violationBackoffMaxMillis";

  /**
   * Property: how long a session must run without a violation before the violation count resets,
   * in ms (default 600000).
   */
  public static final String VIOLATION_CLEAN_RESET_PROPERTY =
      "cardano.bean.relay.violationCleanResetMillis";

  /**
   * The consecutive violation closes after a session. A session that ran clean for {@link
   * #VIOLATION_CLEAN_RESET_PROPERTY} starts the count afresh: a violation after it is the first in
   * a row, an ordinary close resets to zero. A shorter session keeps the count, and a violation
   * adds one, so a short clean session between two violations does not reset the backoff and a
   * bad tx every few hours never builds the count up.
   */
  static int nextViolationCloses(int closes, boolean violation, long sessionMillis) {
    boolean clean = sessionMillis >= Long.getLong(VIOLATION_CLEAN_RESET_PROPERTY, 600_000L);
    if (violation) {
      return clean ? 1 : closes + 1;
    }
    return clean ? 0 : closes;
  }

  /**
   * The wait before the next dial: the violation backoff only when THIS close was a violation
   * close; any other end (a relay redeploy, a prober reap, a failed dial) waits the ordinary {@link
   * #backoffMillis}, whatever the violation count.
   */
  static long redialWaitMillis(
      boolean violation, int violationCloses, long base, int failedDials, double unit) {
    return violation
        ? violationBackoffMillis(base, violationCloses, unit)
        : backoffMillis(base, failedDials, unit);
  }

  /** Backhaul links closed on a protocol violation, node-wide ({@code /metrics}). */
  private static final java.util.concurrent.atomic.LongAdder VIOLATION_CLOSES =
      new java.util.concurrent.atomic.LongAdder();

  /** Per relay {@code host:port}: the violation backoff now running, ms; 0 when none. */
  private static final java.util.Map<String, Long> VIOLATION_BACKOFF_MS =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** Backhaul links closed on a protocol violation since boot. */
  public static long violationCloses() {
    return VIOLATION_CLOSES.sum();
  }

  /** Per relay, the violation backoff of its current redial wait in ms (0 when ordinary). */
  public static java.util.Map<String, Long> violationBackoffMs() {
    return new java.util.TreeMap<>(VIOLATION_BACKOFF_MS);
  }

  /**
   * The wait after {@code closes} consecutive violation closes: {@code base} doubled per close,
   * capped at {@link #VIOLATION_BACKOFF_MAX_PROPERTY}, plus up to 50% jitter. A peer whose fault
   * repeats on every session (a poison the txid set does not catch) cannot cycle the link at the
   * base delay: OWNER 2026-12-18, after a violation began closing the connection.
   */
  static long violationBackoffMillis(long base, int closes, double unit) {
    long cap = Math.max(base, Long.getLong(VIOLATION_BACKOFF_MAX_PROPERTY, 300_000L));
    long grown = Math.max(1, base);
    for (int i = 0; i < closes && grown < cap; i++) {
      grown *= 2;
    }
    grown = Math.min(grown, cap);
    return grown + (long) (grown * 0.5 * unit);
  }

  /**
   * The wait before the next dial: {@code base} doubled per consecutive failed dial beyond the
   * first (capped at {@value #MAX_RECONNECT_BACKOFF_MILLIS} ms, never below {@code base}), plus up
   * to 50% jitter from {@code unit} in [0,1) so a fleet of producers does not redial in lockstep.
   */
  static long backoffMillis(long base, int failedDials, double unit) {
    long grown = base;
    for (int i = 1; i < failedDials && grown < MAX_RECONNECT_BACKOFF_MILLIS; i++) {
      grown *= 2;
    }
    grown = Math.max(base, Math.min(grown, MAX_RECONNECT_BACKOFF_MILLIS));
    return grown + (long) (grown * 0.5 * unit);
  }

  /**
   * N-PROMO: block until the relay has promoted this bearer, i.e. until the first SDU arrives on an
   * id outside {@link RelayUpstreamProtocols#PRE_AUTH_PROTOCOLS}. The relay sends nothing there
   * before it calls {@code allowedProtocols(PROTOCOLS)}, and after it always starts its KeepAlive
   * probe and chain follow at once, so this is evidence, not a guess.
   *
   * <p>The timeout is a failure bound, not the signal: if no evidence arrives within {@link
   * #promotionTimeoutMillis()} the relay kept this bearer un-promoted (it lost a RELAY-7 preemption
   * claim, or it is wedged), and starting an initiator would only get the bearer killed. The thrown
   * exception takes the serve loop's drop path: DOWN, back off, re-dial.
   */
  private static void awaitPromotion(
      CompletableFuture<Integer> promoted, String relayHost, int relayPort)
      throws InterruptedException {
    long timeoutMillis = promotionTimeoutMillis();
    try {
      promoted.get(timeoutMillis, TimeUnit.MILLISECONDS);
    } catch (TimeoutException notPromoted) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "producer: relay %s:%d authenticated us but did not promote the backhaul within %d ms"
                  + " — re-dialing without starting mini-protocol 4",
              relayHost, relayPort, timeoutMillis));
      throw new MuxException("relay did not promote the backhaul within " + timeoutMillis + " ms");
    } catch (ExecutionException bearerGone) {
      throw bearerGone.getCause() instanceof RuntimeException re
          ? re
          : new MuxException("backhaul closed before promotion", bearerGone.getCause());
    }
  }

  /**
   * The {@link #awaitPromotion} failure bound in ms: {@value #PROMOTION_TIMEOUT_PROPERTY}, default
   * {@value #DEFAULT_PROMOTION_TIMEOUT_MILLIS}. The default covers the relay's own worst case — its
   * 10 s handshake+auth read bound plus its 10 s RELAY-7 wait for a preempted incumbent to yield —
   * with margin, and stays well inside the steady-state read timeout.
   */
  static long promotionTimeoutMillis() {
    return Long.getLong(PROMOTION_TIMEOUT_PROPERTY, DEFAULT_PROMOTION_TIMEOUT_MILLIS);
  }

  /** P3.2 (6.3): mark the egress UP and seed the served tip (no-op when no status is wired). */
  static void markUp(RelayEgressStatus status, ChainReader chainToServe) {
    if (status == null) {
      return;
    }
    long now = System.nanoTime();
    status.markUp(now);
    status.markServed(servedTipBlockNo(chainToServe, status, now), now);
  }

  /** P3.2 (6.3): refresh the served tip block number from the chain we are serving the relay. */
  static void markServed(RelayEgressStatus status, ChainReader chainToServe) {
    if (status != null) {
      long now = System.nanoTime();
      status.markServed(servedTipBlockNo(chainToServe, status, now), now);
    }
  }

  /** P3.2 (6.3): record the egress DOWN (no-op when no status is wired). */
  private static void markDown(RelayEgressStatus status, String reason) {
    if (status != null) {
      status.markDown(reason, System.nanoTime());
    }
  }

  /**
   * P3.2 (6.3): emit the 📤 relay-egress heartbeat if at least {@value #EGRESS_HEARTBEAT_MILLIS} ms
   * have elapsed since the previous one; returns the (possibly advanced) last-beat timestamp. No-op
   * when no status is wired.
   */
  private static long maybeHeartbeat(RelayEgressStatus status, long lastBeatNanos) {
    if (status == null) {
      return lastBeatNanos;
    }
    long now = System.nanoTime();
    if (now - lastBeatNanos >= EGRESS_HEARTBEAT_MILLIS * 1_000_000L) {
      LOG.log(System.Logger.Level.INFO, status.heartbeatLine(now, EGRESS_DOWN_ALARM_MILLIS));
      return now;
    }
    return lastBeatNanos;
  }

  /**
   * The block number of the tip we are currently serving the relay ({@code -1} on any failure).
   *
   * <p>WS79 (WS77-REVIEW F6): a failure is loud — WARNING, naming the cause — not the silent {@code
   * -1} this used to return with no trace. This is heartbeat telemetry only: the relay serve path
   * itself already fails loudly elsewhere (egress status DOWN / reconnect), so the behaviour here
   * (return {@code -1}) is unchanged and no remedy beyond that is needed — the served-tip gauge
   * recovers on its own once the reader does.
   */
  static long servedTipBlockNo(ChainReader chainToServe) {
    return servedTipBlockNo(chainToServe, null, 0L);
  }

  /**
   * As {@link #servedTipBlockNo(ChainReader)}, rate-limiting the failure WARNING per relay: the
   * park loop calls this once a second, so a persistently failing reader would otherwise log a
   * line per second per relay (ZD107). With a {@code status}, a failure logs once and then at most
   * once per heartbeat interval until a read succeeds; with {@code null} it always logs.
   */
  static long servedTipBlockNo(ChainReader chainToServe, RelayEgressStatus status, long nowNanos) {
    try {
      long blockNo = chainToServe.tip().blockNo();
      if (status != null) {
        status.tipReadOk();
      }
      return blockNo;
    } catch (RuntimeException e) {
      long intervalNanos = EGRESS_HEARTBEAT_MILLIS * 1_000_000L;
      if (status == null || status.tipFailureLogDue(nowNanos, intervalNanos)) {
        LOG.log(
            System.Logger.Level.WARNING,
            "relay-egress: served-tip read failed ("
                + e.getMessage()
                + ") — heartbeat reports -1");
      }
      return -1;
    }
  }

  /**
   * A2: the relay-egress reader wrap — the producer→relay serve path decorated so every announce
   * (ChainSync RollForward) and pull (BlockFetch) is tagged {@link DiffusionPath#RELAY_EGRESS} and
   * fed to {@code diffusion}. Extracted (and public) so the wiring is unit-testable without a live
   * TCP round trip. The peer label ({@code relay-egress:<host>:<port>}) only names the link in the
   * decorator's own throttled log; the tracker keys diffusion by block hash, not by peer. A {@link
   * DiffusionObserver#NOOP} observer yields a transparent, non-recording decorator.
   */
  public static ChainReader egressReader(
      ChainReader chainToServe, String relayHost, int relayPort, DiffusionObserver diffusion) {
    return new LoggingChainReader(
        chainToServe,
        "relay-egress:" + relayHost + ":" + relayPort,
        diffusion,
        DiffusionPath.RELAY_EGRESS);
  }

  /**
   * #92: start the producer→relay app-level KeepAlive prober on {@code mux}'s KeepAlive initiator
   * channel, on its own virtual thread. It probes the relay every {@link
   * #BACKHAUL_KEEPALIVE_INTERVAL_MILLIS} with a {@link #BACKHAUL_KEEPALIVE_DEADLINE_MILLIS}
   * response deadline; when the relay stops answering (the backhaul stalled/black-holed) the probe
   * throws and {@link KeepAliveRunner#runPeriodic} returns, so the {@code finally} closes the mux —
   * which trips {@code serve}'s park loop into a re-dial. The prober is the KeepAlive
   * <em>initiator</em>; the producer separately runs the KeepAlive <em>responder</em> (in {@link
   * N2nResponders}) that answers the relay's own probes, so the two directions coexist on the one
   * id-8 sub-flow pair (the mux keys initiator and responder channels apart). Extracted
   * (package-private) so it is unit coverable. Mirrors {@link RelayUpstreamListener}'s #90 prober
   * exactly.
   */
  static void startBackhaulProber(Mux mux, BooleanSupplier running) {
    startBackhaulProber(mux, running, reason -> {});
  }

  /**
   * As {@link #startBackhaulProber(Mux, BooleanSupplier)}; {@code onDrop} receives the reason when
   * the prober decides the link is dead (also logged at WARNING). The probe is {@link
   * KeepAliveClient#probeRttTolerant}: a reply that is merely late on a busy link does not drop it.
   */
  static void startBackhaulProber(Mux mux, BooleanSupplier running, Consumer<String> onDrop) {
    KeepAliveClient prober =
        new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
    // HC14: a fresh cookie per probe (KeepAlive.nextCookie), so a stale or pre-sent echo cannot
    // satisfy a later probe and the measured RTT is this probe's own.
    int[] cookie = {KEEP_ALIVE_COOKIE};
    Thread.ofVirtual()
        .name("producer-upstream-keepalive")
        // WS78: the finally closes the mux on any exit; an Error is also counted and logged.
        .uncaughtExceptionHandler(
            PeerThreadFailures.endsConnection("producer-upstream-keepalive", mux))
        .start(
            () -> {
              try {
                KeepAliveRunner.runPeriodic(
                    BACKHAUL_KEEPALIVE_INTERVAL_MILLIS,
                    running,
                    () -> {
                      try {
                        cookie[0] = KeepAlive.nextCookie(cookie[0]);
                        prober.probeRttTolerant(
                            cookie[0], mux::lastIngressNanos, BACKHAUL_TOLERANCE);
                      } catch (RuntimeException failed) {
                        if (!mux.isClosed()) { // else the closer already logged its own reason
                          String why = "keep-alive prober closed the link: " + failed.getMessage();
                          onDrop.accept(why);
                          LOG.log(
                              System.Logger.Level.WARNING, "producer-upstream-keepalive: " + why);
                        }
                        throw failed;
                      }
                    },
                    null);
              } finally {
                mux.close();
              }
            });
  }

  /** Reap the connection-owned worker even when the block source has no new forge. */
  static void stopPushWorker(Thread worker) {
    if (worker == null) {
      return;
    }
    worker.interrupt();
    // Teardown also runs after the serving thread was interrupted. Still join the worker,
    // then restore that status so shutdown cannot accidentally turn into a reconnect.
    boolean interrupted = Thread.interrupted();
    long deadline = System.nanoTime() + 2_000_000_000L;
    try {
      while (worker.isAlive()) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
          LOG.log(System.Logger.Level.WARNING, "relay block-push worker did not stop within 2 s");
          break;
        }
        try {
          worker.join(java.time.Duration.ofNanos(remaining));
        } catch (InterruptedException stopped) {
          interrupted = true;
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static void closeQuietly(Mux mux) {
    if (mux != null) {
      mux.close();
    }
  }

  /** Best-effort {@link N2nResponders#startLeios} teardown — never lets a close failure escape. */
  private static void closeLeiosQuietly(AutoCloseable leios) {
    if (leios != null) {
      try {
        leios.close();
      } catch (Exception ignored) {
        // best-effort cleanup
      }
    }
  }

  /** Sleep {@code millis} unless interrupted; returns false if interrupted (stop the loop). */
  private static boolean sleep(BooleanSupplier running, long millis) {
    if (!running.getAsBoolean()) {
      return false;
    }
    try {
      Thread.sleep(millis);
      return true;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
