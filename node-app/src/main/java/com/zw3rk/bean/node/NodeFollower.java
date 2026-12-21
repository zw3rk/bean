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
package com.zw3rk.bean.node;

import com.zw3rk.bean.consensus.AsyncForgeTelemetry;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.consensus.LeiosHeaderFormatDetector;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.diagnostics.UtxoDiagnostics;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.StrictWireValidation;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlock;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifier;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.PeerConnectionException;
import com.zw3rk.bean.network.protocols.handshake.PeerConnector;
import com.zw3rk.bean.network.protocols.keepalive.KeepAlive;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveRunner;
import com.zw3rk.bean.network.protocols.keepalive.RttTracker;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotifyServer;
import com.zw3rk.bean.network.protocols.leios.LeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.LeiosVotesServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteMalformedException;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteUncompressedSignatureException;
import com.zw3rk.bean.network.protocols.objectdiffusion.PerasSessionRegistry;
import com.zw3rk.bean.node.bench.StageTimer;
import com.zw3rk.bean.node.leios.LeiosFollow;
import com.zw3rk.bean.node.leios.LeiosFollowSink;
import com.zw3rk.bean.node.perf.jfr.BlockEvents;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.node.relay.LoggingChainReader;
import com.zw3rk.bean.node.relay.MempoolTxConsumer;
import com.zw3rk.bean.node.relay.MempoolTxProvider;
import com.zw3rk.bean.node.relay.N2nDuplex;
import com.zw3rk.bean.observability.trace.TraceEvents;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ChainExtension;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.VolatileDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * The M1 "talk &amp; follow" composition: over one connection, negotiate the handshake, round-trip
 * a keep-alive, learn the tip and fetch that block (storing it), then follow the chain forward for
 * a few headers. This is the integration point for all four M1 mini-protocols (handshake,
 * keep-alive, chain-sync, block-fetch) plus storage — no ledger validation yet.
 */
public final class NodeFollower {

  /** What one follow run accomplished. */
  public record Summary(
      int negotiatedVersion,
      Tip tip,
      long persistedBlockNo, // -1 if nothing was persisted
      int headersFollowed,
      long lastFollowedBlockNo,
      int keepAliveCookie) {}

  private static final System.Logger LOG = System.getLogger(NodeFollower.class.getName());

  private static final int KEEP_ALIVE_COOKIE = 0x1234;

  /**
   * How often to probe keep-alive while following. The relay resets a connection whose KeepAlive
   * liveness timer expires (observed ~97 s on Preview, and bean's own server times out at ~60 s) —
   * even while we actively fetch on ChainSync/BlockFetch, because KeepAlive is a separate
   * mini-protocol with its own timer. 20 s gives several probes before either timeout.
   */
  private static final long KEEP_ALIVE_INTERVAL_MILLIS = 20_000;

  /**
   * #124: the producer-grade single-peer follow stall window. The {@link #follow} loop BLOCKS in
   * {@code chainSync.receiveNext()}; a peer that <em>keepalive-masks</em> a ChainSync freeze (it
   * keeps the mux alive — the KeepAlive mini-protocol, id 8 — but stops rolling headers forward)
   * leaves the follow blocked with a chronically stale tip, because the mux read timeout ({@link
   * com.zw3rk.bean.network.mux.Mux#DEFAULT_READ_TIMEOUT_MILLIS 135 s}) never fires while KeepAlive
   * traffic flows. For a block producer that is fatal — every forge then lands on a stale parent
   * and is orphaned (166 orphaned / 0 adopted on magic-164). The multi-peer follow already has
   * {@link FollowStallWatchdog} ({@code MultiPeerFollower}); this ports it to the {@code --target}
   * path.
   *
   * <p>12&nbsp;s sits in the producer 10–15&nbsp;s band — deliberately <b>not</b> the multi-peer
   * 150&nbsp;s {@code STALL_RECOVERY_MILLIS} backstop, which {@code
   * Regression_slow_peer_keeps_follow_behind} documents is far too slow for a producer.
   *
   * <p><b>FOLLOW-8 (2026-07-13 deep review §A) — gate on peer-ahead, not wall-clock.</b> A bare
   * 12&nbsp;s window fires on <em>ordinary</em> low-density inter-block gaps: on an f=0.05 net the
   * mean gap is ~20&nbsp;s, so most gaps overrun the window (essentially every block on the
   * 1&nbsp;s-slot leios net), and each fire needlessly closes the mux — tearing down that
   * connection's diffusion bundle — then re-anchors, exactly the wall-clock miscalibration the
   * reverted #177 multi-peer watchdog had. The fix mirrors the multi-peer path: the watchdog fires
   * only when the frozen tip is <em>also behind the peer</em> — the peer advertised (via the
   * intersect / a {@link ChainSyncMessage.RollForward#tip() RollForward} tip) a block number
   * strictly greater than our adopted tip, so a block exists we are not fetching (a genuine
   * keepalive-masked fetch-stall). When the peer is level with us (a normal quiet gap, nothing to
   * fetch) a reconnect would get nothing new, so it does NOT fire — the tip stays fresh at disk
   * cost, not a reconnect storm. Until the first peer tip is learned the gate is open
   * (assume-ahead), so a peer that anchors then goes silent from the start is still recovered.
   * Overridable per-process via {@code -Dcardano.bean.follow.stall.millis} (window) and {@code
   * -Dcardano.bean.follow.stall.sample.millis} (sample cadence).
   */
  private static final long DEFAULT_FOLLOW_STALL_MILLIS = 12_000L;

  /**
   * How often the stall watchdog samples the chain tip (see {@link #DEFAULT_FOLLOW_STALL_MILLIS}).
   */
  private static final long DEFAULT_FOLLOW_STALL_SAMPLE_MILLIS = 2_000L;

  private static long followStallMillis() {
    return Long.getLong("cardano.bean.follow.stall.millis", DEFAULT_FOLLOW_STALL_MILLIS);
  }

  private static long followStallSampleMillis() {
    return Long.getLong(
        "cardano.bean.follow.stall.sample.millis", DEFAULT_FOLLOW_STALL_SAMPLE_MILLIS);
  }

  /**
   * A-MED-07: how long ONE batch body-fetch may be in flight before the stall watchdog stops
   * crediting it as progress and may force-close the bearer. Deliberately much larger than the 12 s
   * tip-freeze window — that window detects a ChainSync freeze, whereas a heavy (Leios) batch on a
   * slow link legitimately transfers for far longer — and comfortably under the 135 s mux read
   * backstop, so a genuinely hung BlockFetch is still broken by us and not left to the socket. With
   * the batch byte cap ({@link #MAX_FETCH_BATCH_BYTES}) this bounds one batch to ~8 MiB in 60 s,
   * i.e. it only stops crediting a fetch that is moving under ~140 KB/s. Overridable via {@code
   * -Dcardano.bean.follow.fetch.stall.millis}.
   */
  private static final long DEFAULT_FOLLOW_FETCH_STALL_MILLIS = 60_000L;

  private static long followFetchStallMillis() {
    return Long.getLong(
        "cardano.bean.follow.fetch.stall.millis", DEFAULT_FOLLOW_FETCH_STALL_MILLIS);
  }

  /**
   * A-MED-07: the largest buffered run one batch BlockFetch may carry, by charged body bytes — the
   * single-peer counterpart of the multi-peer {@code ChainDbReorgExecutor.DEFAULT_MAX_ADOPT_BYTES}
   * (same 8 MiB), so one batch stays fetchable inside the follow's stall window on any block size.
   */
  static final long MAX_FETCH_BATCH_BYTES = 8L * 1024 * 1024;

  /**
   * A-MED-07: the size charged for a header that declares no body size (Leios ranking blocks
   * declare ≈0 while their fetched payload is large) — the multi-peer {@code
   * ChainDbReorgExecutor.DEFAULT_UNKNOWN_BODY_NOMINAL_BYTES} value, so an under-declaring net is
   * bounded to a small fetchable COUNT (≈16 with these defaults) instead of leaving the cap inert.
   */
  static final long UNKNOWN_BODY_NOMINAL_BYTES = 512L * 1024;

  private NodeFollower() {}

  /**
   * Connect to {@code host:port} on the given network magic and run one follow pass, persisting the
   * tip block and following {@code headersToFollow} headers.
   */
  public static Summary followOnce(
      String host, int port, long networkMagic, VolatileDb db, int headersToFollow) {
    PeerConnector.Connected connected = connectAndHandshake(host, port, networkMagic, true);
    try (Mux mux = connected.mux()) {
      HandshakeResult.Accepted accepted = connected.accepted();

      int cookie =
          new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE)).probe(KEEP_ALIVE_COOKIE);

      ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      ChainSyncMessage atOrigin = chainSync.findIntersect(List.of(Point.ORIGIN));
      if (!(atOrigin instanceof ChainSyncMessage.IntersectFound found)) {
        throw new ProtocolException("origin not found: " + atOrigin);
      }
      Tip tip = found.tip();

      // Fetch and persist the tip block by its point.
      BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
      List<byte[]> blocks = blockFetch.fetchRange(tip.point(), tip.point());
      long persisted = -1;
      if (!blocks.isEmpty()) {
        db.put(tip.blockNo(), blocks.get(0));
        persisted = tip.blockNo();
      }

      // Follow forward: position at the tip, consume the cursor RollBackward,
      // then stream the next headers.
      chainSync.findIntersect(List.of(tip.point()));
      chainSync.requestNext(); // RollBackward to the intersection point
      int followed = 0;
      long lastBlockNo = tip.blockNo();
      for (int i = 0; i < headersToFollow; i++) {
        ChainSyncMessage update = chainSync.requestNext();
        if (update instanceof ChainSyncMessage.RollForward rollForward) {
          BlockHeader header = BlockHeader.decode(rollForward.header());
          if (header.isConway()) {
            lastBlockNo = header.blockNo();
            followed++;
          }
        }
        // RollBackward (a rare tip change) is simply skipped for M1.
      }

      return new Summary(accepted.version(), tip, persisted, followed, lastBlockNo, cookie);
    }
  }

  /**
   * DRY-2: {@link PeerConnector#connect} + this class's own failure policy — a refused handshake
   * surfaces as this class's {@link ProtocolException} (unchanged message/type for every existing
   * catcher of a {@code NodeFollower} connection failure; a connect/negotiate failure that is NOT a
   * refusal, e.g. the TCP connect itself failing, propagates unwrapped exactly as before).
   */
  private static PeerConnector.Connected connectAndHandshake(
      String host, int port, long networkMagic, boolean initiatorOnly) {
    try {
      PeerConnector.Connected connected =
          PeerConnector.connect(
              host,
              port,
              10_000,
              networkMagic,
              initiatorOnly,
              0,
              PerasSessionRegistry.localPerasSupport());
      // Wave P4 (C-2 path 4): pull Peras certs/votes from this peer iff negotiated + a boot
      // session exists; a duplex (serving) connection also answers the peer's Peras pull.
      PerasSessionRegistry.startInitiator(connected.mux());
      // NEW CRITICAL-1: do NOT startResponder here on the !initiatorOnly path — the sole
      // such caller always runs N2nDuplex.start(mux, ...) below, which starts the Peras
      // responders exactly once. (PerasDiffusionWiring also makes a duplicate a no-op.)
      return connected;
    } catch (PeerConnectionException e) {
      throw new ProtocolException("handshake refused: " + e.result());
    }
  }

  /**
   * #165: whether the OUTBOUND chain-sync/diffusion follow bearer opens the demo Leios EB wire
   * (DemoLeiosNotify mux 18 / DemoLeiosFetch mux 19) — the single seam that gates {@link #follow}'s
   * demo block. <b>Always {@code false}.</b>
   *
   * <p>The live magic-164 relay <em>withholds/resets</em> {@code LeiosNotify} when the same N2N
   * connection also runs continuous chain-sync (see {@link LeiosEbFollower#follow} "Why dedicated"
   * + {@code lode/research/leios/testnet-wire.md}); the observed failure was {@code p18.r r1/s0} /
   * {@code p19.r r1/s0} then {@code Connection reset}, which froze the follow (CPU→0, tip stuck).
   * The demo EB wire therefore rides its own <b>dedicated</b> connection ({@code leios-eb-fetch} /
   * {@link LeiosEbFollower#follow}) + the inbound {@code --listen} serve — never this chain-sync
   * bearer, even when a live {@code demoLeiosStore} is threaded through here for those other paths.
   * Kept as an explicit, tested seam ({@code Regression_165_*}) so the wire cannot silently creep
   * back onto this link.
   */
  public static boolean followBearerOpensDemoLeios(LeiosRelayStore demoLeiosStore) {
    return false;
  }

  /** The {@link PeerThreadFailures} role a LeiosNotify protocol violation is counted under. */
  static final String DEMO_EB_VIOLATION_ROLE = "consume-demo-leios-eb-violation";

  /**
   * Run the demo-wire EB/vote consumer of one connection. These LeiosNotify protocol violations
   * close the whole connection, counted under {@link #DEMO_EB_VIOLATION_ROLE} and logged, as
   * upstream does (rc-2026w47 {@code throwIO LeiosNotifyMalformedVote}, {@code
   * NodeToNode.hs:745-751} at d91b35575) and as bean's standing follower and offer intake do: an
   * in-window vote whose signature is not a G1 point ({@link LeiosVoteMalformedException}), a vote
   * signature without the compression flag ({@link LeiosVoteUncompressedSignatureException}), and a
   * message out of the W41 discipline or an EB body that fails its check ({@link
   * ProtocolException}). Other decoder failures (a wrong field length or arity, a CBOR error) are
   * plain {@code IllegalStateException}s that cannot be told from a local fault here; they keep the
   * old behaviour on this path (upstream would close for them too).
   *
   * <p>Anything else ends this consumer only, as the catch here always did. Its comment and the
   * commit that added it (785439f9b, B3.4b) name the case it guards: the connection dropping under
   * the consumer, which surfaces as a {@code MuxException} from {@code receiveItem} once the mux
   * closes; the consumer then ends quietly with the connection the other threads already lost.
   * Tearing down a live connection for a non-protocol fault is not its job. (Production does not
   * reach this today: {@link #followBearerOpensDemoLeios} is always {@code false}, #165.)
   */
  static void consumeDemoLeiosEb(Mux mux, Runnable consumer) {
    try {
      consumer.run();
    } catch (RuntimeException ended) {
      if (isLeiosNotifyViolation(ended)) {
        LOG.log(
            System.Logger.Level.WARNING,
            "🌿 LeiosNotify protocol violation from "
                + mux.peerLabel()
                + " ("
                + ended.getClass().getSimpleName()
                + ": "
                + ended.getMessage()
                + ") — closing the connection, as upstream does");
        PeerThreadFailures.connectionFailedQuietly(
            DEMO_EB_VIOLATION_ROLE, mux.peerLabel(), ended, mux);
      }
      // Otherwise the connection dropped: end the consumer with it, like the servers above.
    }
  }

  /** Whether {@code e} is a LeiosNotify protocol violation that ends the peer's connection. */
  static boolean isLeiosNotifyViolation(Throwable e) {
    return e instanceof LeiosVoteMalformedException
        || e instanceof LeiosVoteUncompressedSignatureException
        || e instanceof ProtocolException;
  }

  /**
   * Durable single-peer follow: over one reconnecting connection, resume from our stored tip,
   * persist every block the peer rolls forward, reorg on a RollBackward, and reconnect after {@link
   * FollowParams#reconnectBackoffMillis()} until {@link FollowParams#running()} goes false (H-6 —
   * the durable replacement for the one-shot {@link #followOnce}). Every optional behaviour — the
   * phase-1 {@link BlockValidator} + Praos {@link HeaderMonitor} monitors (CONS-2/CONS-1), the
   * Leios consumer/producer seams (M8.1/M9), the #116/#165 demo-wire store, the #114 {@link
   * ForgeAdoptionTracker}, the #171 shared {@link SinglePeerForkReorg}, and the #168 {@link
   * LeiosHeaderFormatDetector} — is carried by {@link FollowParams}; an absent seam behaves exactly
   * as the old overload's {@code null} default.
   *
   * <p><b>REUSE-1 step (3)</b> (2026-07-13 deep review §G): this single entry point replaces the
   * former telescoping {@code follow(...)} overloads. Behaviour-preserving parameter-object
   * refactor only — the follow-loop migration (step (2)) stays owner-gated behind the
   * synthetic-soak gate.
   */
  /**
   * R2 NEW M-1: the fork reorg for a single-peer follow — the shared producer instance when given,
   * else a private strict-Praos one carrying the boot Peras session's live weight snapshot (a
   * single-peer non-producer relay is a fork-choice participant too; with no boot session it is
   * exactly the legacy empty-snapshot reorg). Package-visible for the regression.
   */
  static SinglePeerForkReorg newForkReorg(
      com.zw3rk.bean.storage.ChainDb chainDb,
      com.zw3rk.bean.consensus.runtime.BlockSink ledger,
      SinglePeerForkReorg sharedForkReorg,
      SinglePeerValidationWindow forkValidationWindow) {
    if (sharedForkReorg != null) {
      return sharedForkReorg;
    }
    var bootSession = PerasDiffusionWiring.bootSession();
    return new SinglePeerForkReorg(
        chainDb,
        ledger,
        false,
        forkValidationWindow,
        bootSession != null ? bootSession.certStore()::weightSnapshot : null);
  }

  public static void follow(FollowParams p) {
    String host = p.host();
    int port = p.port();
    long networkMagic = p.networkMagic();
    ChainDb chainDb = p.chainDb();
    BooleanSupplier running = p.running();
    long reconnectBackoffMillis = p.reconnectBackoffMillis();
    Mempool mempool = p.mempool().orElse(null);
    Point fallbackStart = p.fallbackStart().orElse(null);
    BlockSink ledger = p.ledger().orElse(null);
    BlockValidator blockValidator = p.blockValidator().orElse(null);
    HeaderMonitor headerMonitor = p.headerMonitor().orElse(null);
    // W42-DEV-2: a W41 single-peer follow whose monitor has no Leios schedule would judge every
    // Dijkstra header PARAMETERS_UNKNOWN after the dial. That is our configuration. Refuse first.
    // A null monitor does not run those checks. UP_TO_W36 does not either (the live producer).
    if (headerMonitor != null) {
      MultiPeerFollowBoot.requireLeiosScheduleWhenW41HeadersAreJudged(
          headerMonitor.leiosParamsOrNull());
    }
    LeiosFollowSink leiosSink = p.leiosSink().orElse(null);
    LeiosProducerStore leiosStore = p.leiosStore().orElse(null);
    LeiosRelayStore demoLeiosStore = p.demoLeiosStore().orElse(null);
    ForgeAdoptionTracker forgeAdoption = p.forgeAdoption().orElse(null);
    SinglePeerForkReorg sharedForkReorg = p.sharedForkReorg().orElse(null);
    SinglePeerValidationWindow forkValidationWindow = p.forkValidationWindow().orElse(null);
    LeiosHeaderFormatDetector leiosHeaderDetector = p.leiosHeaderDetector().orElse(null);
    // WS97: the earliest safe point to start a closure prefetch — the instant a ChainSync header
    // decodes an EB announcement, well before the announcing RB's body is even fetched. NONE
    // (never wired) is the historical behaviour, where only the apply-time trigger inside
    // EbFoldingBlockSink's fold runs.
    EbFoldingBlockSink.ClosurePrefetcher closurePrefetcher =
        p.closurePrefetcher().orElse(EbFoldingBlockSink.ClosurePrefetcher.NONE);
    Path dumpDir = p.dumpDir(); // CLEAN-3: bad-block dump directory, honours --db-dir
    // WS64: wedge forensics for an enforced block-path rejection (phase-1/phase-2/L-SDH/header) —
    // one structured log line, a bounded on-disk capture under dumpDir/rejected-blocks (dumpDir is
    // db/<net> by default, --db-dir otherwise — the same root the corrupt-block dump already
    // uses), a per-block-hash rate limit and per-cause /metrics counters.
    RejectedBlockForensics forensics = new RejectedBlockForensics(dumpDir);
    // WS64 item 4: publish it for ServeStage's /metrics supplier, when the caller wants that
    // (FollowStage does; a test building FollowParams directly usually does not).
    p.forensicsRef().ifPresent(ref -> ref.set(forensics));
    // Per-peer KeepAlive RTT, smoothed across reconnects (one upstream peer for this follower). The
    // upstream we dial is OUTBOUND from our point of view, though that dial may itself traverse the
    // operator's reverse SSH forward to reach a tunnelled relay (#49).
    String peerId = host + ":" + port;
    RttTracker rttTracker = new RttTracker();
    // Whether this is the FIRST connection of the process (vs an in-process reconnect after a relay
    // drop). The cross-restart overlay reconciliation — the #74 realign heal that rewinds an
    // overlay
    // whose persisted checkpoint raced ahead of the durable chain-store tip — is a START-OF-PROCESS
    // concern: it reconciles state two prior runs left inconsistent. It must run ONCE, not on every
    // reconnect. Re-running it per reconnect rewound the LIVE, correctly-advanced overlay backward
    // whenever the chain-store tip transiently dipped below it mid-rebuild, so a from-genesis
    // overlay rebuild never completed against a relay that drops every few minutes — the overlay
    // reset once but the follow "resumed from slot 0" on every reconnect (magic-164, 2026-06-25).
    boolean firstConnection = true;
    // #170: single-peer fork choice. This is the --target follow (no --peers); the multi-peer path
    // has its own reorg, so bean's producer, when it forges onto its own tip and the network beats
    // it, would otherwise strand on that private fork (100% orphan, #114). The buffer accumulates
    // the competing branch the upstream serves that forks below our tip and reorgs onto it once it
    // is strictly longer. Reset per connection (a reconnect re-anchors via findIntersect) and after
    // a peer RollBackward.
    //
    // #171: on the single-peer PRODUCER path the caller passes a SHARED instance (equal-height
    // abandon policy on) so the producer can read its lock-free defer snapshot; a pure follower
    // (null) gets its own private strict-Praos instance, exactly as in #170. Either way ALL reorg /
    // sink mutation happens here, on this one follow thread.
    SinglePeerForkReorg forkReorg =
        newForkReorg(chainDb, ledger, sharedForkReorg, forkValidationWindow);
    // PERF-14: one bounded, single-consumer FIFO drain (a virtual thread) carries the
    // per-adopted-block follow log for this follow's whole lifetime, so the follow thread never
    // blocks on a synchronized System.out.printf per block — the forge path moved the identical
    // pattern off-thread in #141. Closed in the finally below: a deterministic final flush + join
    // on
    // every exit path, including the graceful-shutdown return inside the loop.
    AsyncForgeTelemetry followLog = new AsyncForgeTelemetry();
    try {
      while (running.getAsBoolean()) {
        // A stray interrupt status must not fail the next connect (an interruptible channel
        // closes on it): absorb it first (see reconnectBackoff).
        if (!StrayInterrupt.absorbPending(SINGLE_PEER_FOLLOW_NAME, running.getAsBoolean())) {
          return;
        }
        forkReorg.reset();
        // Per-connection progress, logged on disconnect: how long this connection lived and how
        // many
        // blocks it followed. Post-fix, each reconnect should make FORWARD progress (a positive
        // count
        // that does not reset to the same range) rather than re-following the same blocks every
        // time.
        long connStartNanos = System.nanoTime();
        long blocksThisConnection = 0;
        // #124: per-connection liveness flag + stall-watchdog handle (started once the mux is up,
        // below). The flag + interrupt in the finally end the watchdog with the connection so it
        // can
        // never force-close the NEXT connection's mux.
        AtomicBoolean connectionAlive = new AtomicBoolean(true);
        // FOLLOW-8: the peer's best-known tip block number, mirrored out of the follow loop's `tip`
        // local so the stall watchdog (a side thread) can gate on peer-ahead. Initialised to
        // MAX_VALUE
        // ("assume ahead") so a peer that anchors then goes silent before advertising any tip is
        // still
        // recovered; overwritten with the peer's real advertised tip on the intersect + every
        // RollForward. peerAhead ≡ peerBestBlockNo > our adopted tip blockNo.
        AtomicLong peerBestBlockNo = new AtomicLong(Long.MAX_VALUE);
        // A-MED-07: wall-clock millis at which the CURRENT batch body-fetch started, or 0 when no
        // fetch is in flight. The 12 s tip-freeze window is a ChainSync-freeze detector; a batch
        // BlockFetch that is still transferring is not that condition, and on a slow link a heavy
        // (Leios) batch legitimately takes longer than the window — so the watchdog used to
        // force-close the mux MID-FETCH on every connection and the follow made zero progress
        // forever. The watchdog now holds off while a fetch is inside its own (much larger) budget,
        // and still breaks a genuinely hung fetch once that budget is exceeded.
        AtomicLong fetchActiveSince = new AtomicLong(0L);
        Thread followWatchdog = null;
        // DIFF-1: this connection ALSO serves our chain (N2nDuplex below), so declare
        // InitiatorAndResponder (initiatorOnly=false) so the upstream may ChainSync our forged
        // blocks back. A refused handshake — or the TCP connect itself failing — is caught by the
        // `catch (RuntimeException disconnect)` below exactly as it was when the connect+negotiate
        // ran inline here (a resource initializer's exception is visible to this try's catches).
        try (Mux mux = connectAndHandshake(host, port, networkMagic, false).mux()) {
          KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
          keepAlive.probe(KEEP_ALIVE_COOKIE); // initial liveness handshake
          // Keep this connection alive across a long catch-up: probe periodically on its own
          // virtual
          // thread (the relay resets us when its KeepAlive timer expires even though we are
          // actively
          // fetching — KeepAlive is a separate mini-protocol). Each probe also measures + records
          // the
          // RTT (#49). Ends when the connection drops (the channel close makes probe() throw), same
          // lifecycle as the tx-diffuse thread below.
          Thread.ofVirtual()
              .name("keepalive")
              .uncaughtExceptionHandler(PeerThreadFailures.endsConnection("keepalive-client", mux))
              .start(() -> periodicKeepAlive(keepAlive, running, rttTracker, peerId, mux::close));
          // #124: producer-grade single-peer stall watchdog. The follow loop below BLOCKS in
          // chainSync.receiveNext(); a keepalive-masked ChainSync freeze (this peer keeps the mux
          // alive but stops rolling forward) would otherwise wedge it until the 135 s mux read
          // backstop, so the producer's tip goes chronically stale and every forge orphans (#124).
          // Sample the chain tip on a side virtual thread; if it stays frozen past the producer
          // window while this connection is up, force-close the bearer — which throws in the
          // blocked
          // receiveNext, so the catch below reconnects and re-anchors via findIntersect. Mirrors
          // the
          // multi-peer FollowStallWatchdog wiring (MultiPeerFollower, #69), ported to the --target
          // path.
          followWatchdog =
              Thread.ofVirtual()
                  .name("follow-stall-watchdog")
                  .uncaughtExceptionHandler(
                      PeerThreadFailures.endsConnection("follow-stall-watchdog", mux))
                  .start(
                      () ->
                          runFollowStallWatchdog(
                              chainDb::tipVersion,
                              () ->
                                  connectionAlive.get()
                                      && running.getAsBoolean()
                                      && !mux.isClosed(),
                              // FOLLOW-8: peer-ahead gate — only a frozen tip that is ALSO behind
                              // the
                              // peer's advertised tip is a real fetch-stall worth a reconnect; a
                              // quiet
                              // gap where we are level with the peer is not (a reconnect gets
                              // nothing).
                              // A-MED-07: and NOT while a batch body-fetch is still inside its own
                              // budget — a transferring fetch is progress, not a ChainSync freeze.
                              () ->
                                  peerBestBlockNo.get()
                                          > chainDb.tip().map(b -> b.blockNo()).orElse(-1L)
                                      && !fetchProgressing(
                                          fetchActiveSince.get(),
                                          System.currentTimeMillis(),
                                          followFetchStallMillis()),
                              followStallMillis(),
                              followStallSampleMillis(),
                              mux::close));
          // Stage 0/1 — full duplex (lode/plan/n2n-multipeer-diffusion.md): run the diffusion
          // bundle
          // on this OUTBOUND connection, so the upstream relay can sync OUR chain — forged blocks
          // diffuse, pulled over the same TCP connection we dialed (no inbound listener,
          // NAT-friendly)
          // — and pull OUR mempool txs, while the provider pushes our submitted txs to the peer.
          // The
          // peer runs its initiators against these once the link is hot. One shared composition
          // with
          // the multi-peer follow (N2nDuplex); it ends when this connection drops.
          N2nDuplex.start(
              mux,
              new LoggingChainReader(
                  new ChainDbChainReader(chainDb), "outbound:" + host + ":" + port),
              new N2nDuplex.TxSide(new MempoolTxProvider(mempool), new MempoolTxConsumer(mempool)),
              // Diffuse txs tagged with the live tip era (Dijkstra after the Conway→Dijkstra fork)
              // so
              // the upstream relay accepts an N2C-submitted tx instead of rejecting it as
              // Conway-era.
              cachedEraIndexSupplier(chainDb));

          // Ouroboros Leios (CIP-0164; M8.1): when a sink is supplied (a Leios peer), layer the
          // four
          // Leios consumer mini-protocols onto this connection — learn/fetch EBs + their txs,
          // receive
          // votes. Off (null) against non-Leios relays, which would otherwise drop us for naming
          // the
          // Leios ids. Ends with the connection, like the diffusion bundle above.
          if (leiosSink != null) {
            LeiosFollow.start(mux, leiosSink, running);
          }
          // M9 T2 (--leios-produce): serve OUR Leios layer to the peer over this same mux —
          // announce
          // our forged EBs (LeiosBlockNotify), serve their bodies (LeiosFetch), and diffuse our
          // votes
          // (LeiosVotes), all from the producer store. Each server runs on its own virtual thread
          // and
          // ends when the connection drops. Null ⇒ not producing Leios (no extra protocols opened).
          if (leiosStore != null) {
            Thread.ofVirtual()
                .name("serve-leios-notify")
                .uncaughtExceptionHandler(
                    PeerThreadFailures.endsConnectionOnError("leios-notify-server", mux))
                .start(
                    new LeiosBlockNotifyServer(
                            mux.responderChannel(MiniProtocolId.LEIOS_BLOCK_NOTIFY), leiosStore)
                        ::run);
            Thread.ofVirtual()
                .name("serve-leios-fetch")
                .uncaughtExceptionHandler(
                    PeerThreadFailures.endsConnectionOnError("leios-fetch-server", mux))
                .start(
                    new LeiosFetchServer(
                            mux.responderChannel(MiniProtocolId.LEIOS_FETCH), leiosStore)
                        ::run);
            Thread.ofVirtual()
                .name("serve-leios-votes")
                .uncaughtExceptionHandler(
                    PeerThreadFailures.endsConnectionOnError("leios-votes-server", mux))
                .start(
                    new LeiosVotesServer(
                            mux.responderChannel(MiniProtocolId.LEIOS_VOTES),
                            leiosStore.votesSource())
                        ::run);
          }
          // #116 (--leios-wire demo): the demo Leios EB wire — DemoLeiosNotify (mux 18) offers +
          // DemoLeiosFetch (mux 19) bodies/txs, both the servers and the consume-demo-leios-eb
          // initiator. #165: this is GATED OFF on the OUTBOUND chain-sync/diffusion bearer
          // (followBearerOpensDemoLeios == false) — the live relay resets a chain-syncing
          // connection
          // that also runs LeiosNotify, which froze the follow. The demo EB layer rides its own
          // dedicated connection (leios-eb-fetch / LeiosEbFollower.follow) + the inbound --listen
          // serve (relay.leiosRelay) instead. Retained behind the seam so a future re-enable of the
          // wire on a NON-chain-syncing link stays a one-line, tested change.
          if (followBearerOpensDemoLeios(demoLeiosStore)) {
            WireGeneration demoWire = p.demoWire();
            Thread.ofVirtual()
                .name("serve-demo-leios-notify")
                .uncaughtExceptionHandler(
                    PeerThreadFailures.endsConnectionOnError("leios-notify-server", mux))
                .start(
                    () ->
                        new DemoLeiosNotifyServer(
                                mux.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                                demoLeiosStore.notificationSource(demoWire),
                                "?",
                                ProtocolViolationLog.shared(),
                                demoWire)
                            .serve(running));
            Thread.ofVirtual()
                .name("serve-demo-leios-fetch")
                .uncaughtExceptionHandler(
                    PeerThreadFailures.endsConnectionOnError("leios-fetch-server", mux))
                .start(
                    () ->
                        new DemoLeiosFetchServer(
                                mux.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID),
                                demoLeiosStore,
                                "?",
                                ProtocolViolationLog.shared(),
                                demoWire)
                            .serve(running));
            // B3.4b (lode/plan/leios-block-adoption-milestone.md): also CONSUME the peer's EBs on
            // the
            // demo wire (initiator on mux 18/19) into the SAME relay store — follow → store →
            // {serve,
            // fold}. This is the demo-wire counterpart of the CIP consumer (LeiosFollow.start
            // above);
            // it populates demoLeiosStore.txsForSlot, which an EbFoldingBlockSink uses to fold an
            // EB-carried spend into the UTxO at RB adoption (else a demo-wire producer's UTxO
            // misses
            // EB-only spends and forges double-spends). Ends with the connection (a closed mux
            // makes
            // receiveItem throw).
            Thread.ofVirtual()
                .name("consume-demo-leios-eb")
                .uncaughtExceptionHandler(
                    PeerThreadFailures.endsConnection("consume-demo-leios-eb", mux))
                .start(
                    () ->
                        consumeDemoLeiosEb(
                            mux,
                            () ->
                                LeiosEbFollower.followInto(
                                    mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                                    mux.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
                                    demoLeiosStore,
                                    Integer.MAX_VALUE,
                                    p.demoWire(),
                                    p.maxEbTxBytesAt())));
          }

          ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
          BlockFetchClient blockFetch =
              new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
          LocliBlockFetchTrace.noteNetwork(networkMagic);
          LocliBlockFetchTrace.Observer fetchTrace = new LocliBlockFetchTrace.Observer();
          blockFetch.setFetchObserver(fetchTrace);
          String remote = host + ":" + port;

          // Resume so the follow NEVER starts ahead of the UTxO overlay (the ledger sink): the
          // earlier (by slot) of the chain store's tip and the overlay's resume point. The overlay
          // is
          // what `query utxo` serves; were the follow to start past it, the blocks in between would
          // never be applied to it — a silent gap in the UTxO view (postmortem
          // 2026-06-12-node-restart-overlay-gap). When the overlay is behind, re-following from its
          // point re-applies the in-between blocks (idempotent on the overlay; chainDb.addBlock
          // rejects blocks it already stores). If the peer no longer has our start point (a deep
          // reorg below our settled blocks), the findIntersect below resyncs from origin.
          Point chainDbTip = chainDb.tip().map(b -> Point.at(b.slotNo(), b.hash())).orElse(null);
          // Resume from the overlay's LIVE applied point (advances per block), falling back to the
          // static startup snapshot point only when nothing has been applied yet (a cold start). So
          // a
          // reconnect mid-catch-up resumes FORWARD from where the overlay actually is, rather than
          // rewinding to the snapshot — the latter made bean loop forever when a relay dropped the
          // connection every ~261 blocks before any block settled (memory
          // catchup-relay-drop-overlay-loop). The no-gap invariant still holds: resumeStart never
          // starts ahead of the (now live) overlay point.
          Optional<LedgerPoint> overlayApplied =
              ledger != null ? ledger.appliedPoint() : Optional.empty();
          Point overlayPoint =
              overlayApplied.map(lp -> Point.at(lp.slot(), lp.hash())).orElse(fallbackStart);
          Point start = resumeFor(firstConnection, chainDbTip, overlayApplied, fallbackStart);
          if (chainDbTip != null
              && overlayPoint != null
              && !overlayPoint.isOrigin()
              && overlayPoint.slotNo() < chainDbTip.slotNo()) {
            // The overlay is genuinely behind the chain store — e.g. a divergent restart (snapshot
            // re-fetched but the chain store not wiped). Re-follow from it to rebuild the UTxO
            // view.
            // With the live point this no longer fires on every catch-up reconnect — only on a real
            // gap.
            LOG.log(
                System.Logger.Level.WARNING,
                String.format(
                    "⚠ resume: UTxO overlay (slot %d) is behind the chain store (slot %d);"
                        + " re-following from the overlay point to rebuild the UTxO view — no gap"
                        + " (see lode/postmortem/2026-06-12-node-restart-overlay-gap.md).",
                    overlayPoint.slotNo(), chainDbTip.slotNo()));
          }
          // #74 — the OTHER divergence: the overlay raced AHEAD of the durable chain-store tip. On
          // a
          // restart the overlay checkpoint can persist further than the chain store, whose volatile
          // (<k) blocks above its durable tip were lost. resumeStart already returns the EARLIER
          // point
          // (the chain store), so the follow re-fetches the window (chainStoreTip, overlayPoint] —
          // but
          // SnapshotUtxoLsm.apply's idempotency guard would SILENTLY SKIP re-applying every block
          // in
          // that window (its slot ≤ the overlay's ahead currentPoint), so the UTxOs created there
          // are
          // never re-added — a permanent gap in `query utxo` (a real 10,000-ADA funding UTxO
          // vanished
          // this way, root-caused live on magic-164, 2026-06-25). LOUDLY surface the invariant
          // violation, then HEAL it: rewind the overlay's applied point to the resume point so the
          // re-followed window is genuinely re-applied (LSM puts/tombstones are idempotent).
          //
          // ONLY on the first connection of the process: this reconciles a cross-RESTART
          // inconsistency
          // (the overlay checkpoint of a PRIOR run persisted past blocks this run's chain store
          // lost).
          // Within one process the overlay's live currentPoint advances per applied block and is
          // always
          // ≤ the chain we have followed, so a reconnect must NOT re-run this heal — re-running it
          // rewound the LIVE, correctly-rebuilt overlay backward whenever the chain-store tip
          // dipped
          // below it mid-rebuild (e.g. a relay rollback the overlay's post-flush window declined),
          // making a from-genesis rebuild "resume from slot 0" on every relay drop and never finish
          // (magic-164, 2026-06-25). After the first connection the overlay's currentPoint is the
          // authority and a reconnect resumes FORWARD from it (resumeFor above).
          if (ledger != null && shouldRealignOverlay(firstConnection, chainDbTip, overlayPoint)) {
            // #75 — the same loud, operator-facing warning the startup banner emits (one wording).
            LOG.log(
                System.Logger.Level.WARNING,
                UtxoDiagnostics.check(
                        java.util.OptionalLong.of(overlayPoint.slotNo()),
                        java.util.OptionalLong.of(chainDbTip.slotNo()))
                    .message());
            boolean healed =
                ledger.realignTo(new LedgerPoint(chainDbTip.slotNo(), chainDbTip.hash()));
            LOG.log(
                System.Logger.Level.WARNING,
                String.format(
                    healed
                        ? "↻ UTxO overlay realigned to slot %d — the (%d, %d] window will be"
                            + " re-applied (gapped view healed in place; no wipe/re-sync needed)."
                        : "  UTxO overlay already at/behind slot %d — nothing to realign.",
                    chainDbTip.slotNo(),
                    chainDbTip.slotNo(),
                    overlayPoint.slotNo()));
            // Recompute the resume after the realign: the overlay is now at the chain-store tip, so
            // resumeStart yields that tip and the window is re-followed forward (no gap).
            overlayApplied = ledger.appliedPoint();
            start = resumeStart(chainDbTip, overlayApplied, fallbackStart);
            overlayPoint = overlayApplied.map(lp -> Point.at(lp.slot(), lp.hash())).orElse(start);
          }
          // Resume diagnostic: where this connection picks up, and why. "live@" means the overlay's
          // live applied point drove it (forward resume); "cold@" means the startup snapshot point
          // (a cold start). Lets an operator see that a reconnect resumes forward, not rewinds.
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "▶ follow: resuming from %s (overlay %s%d, chain store %s)",
                  start.isOrigin() ? "origin" : "slot " + start.slotNo(),
                  overlayApplied.isPresent() ? "live@" : "cold@",
                  overlayPoint == null ? -1 : overlayPoint.slotNo(),
                  chainDbTip == null ? "empty" : "slot " + chainDbTip.slotNo()));
          // The cross-restart overlay reconciliation above has now had its one chance; every later
          // (in-process) reconnect resumes purely from the live overlay point and never rewinds it.
          firstConnection = false;
          ChainSyncMessage intersect = chainSync.findIntersect(List.of(start));
          if (!(intersect instanceof ChainSyncMessage.IntersectFound) && !start.isOrigin()) {
            intersect = chainSync.findIntersect(List.of(Point.ORIGIN));
          }
          // Pipelined chain-sync (perf plan T1.2): keep up to PIPELINE_DEPTH MsgRequestNext in
          // flight
          // so a window of headers costs ~one RTT instead of one round-trip per header — the
          // catch-up
          // bottleneck (~263 ms RTT/header). `received` = the highest block we have a header for
          // (init:
          // our resume tip); `tip` = the peer's best-known tip block number (init: from the
          // intersect,
          // refreshed by every RollForward). We never request past `tip`, so no request blocks on a
          // mid-window AwaitReply; at the tip we keep exactly one request in flight to await the
          // next
          // block. Headers are still batch-fetched in runs (flushBatch). The first reply is the
          // cursor
          // RollBackward to the intersection (not a reorg).
          long received = chainDb.tip().map(b -> b.blockNo()).orElse(-1L);
          long tip =
              intersect instanceof ChainSyncMessage.IntersectFound f ? f.tip().blockNo() : received;
          // FOLLOW-8: record the peer's advertised tip for the stall watchdog's peer-ahead gate —
          // but
          // ONLY from a genuine peer tip (IntersectFound). An IntersectNotFound carries no peer tip
          // we
          // can trust here, so leave the "assume ahead" sentinel intact rather than pinning to
          // `received` (our own tip) — a peer that can't anchor us is exactly one to reconnect
          // from.
          if (intersect instanceof ChainSyncMessage.IntersectFound found) {
            peerBestBlockNo.set(found.tip().blockNo());
          }
          int inFlight = 0;
          boolean cursorPositioned = false;
          List<BufferedHeader> batch = new ArrayList<>();
          while (running.getAsBoolean()) {
            // Top up the window: one request per available pre-tip block, capped at PIPELINE_DEPTH
            // and
            // always ≥1 in flight (to make progress, and to await the next block at the tip).
            int target = (int) Math.max(1, Math.min(PIPELINE_DEPTH, tip - received));
            while (inFlight < target) {
              chainSync.sendRequestNext();
              inFlight++;
            }
            ChainSyncMessage update = chainSync.receiveNext();
            if (update instanceof ChainSyncMessage.AwaitReply) {
              // A request reached the tip; its final Roll* still follows. Flush the buffered run
              // and
              // wait — do NOT count this as a reply (the request stays in flight).
              blocksThisConnection +=
                  timedFlush(
                      fetchActiveSince,
                      () ->
                          flushBatch(
                              networkMagic,
                              chainDb,
                              blockFetch,
                              fetchTrace,
                              remote,
                              batch,
                              ledger,
                              mempool,
                              blockValidator,
                              headerMonitor,
                              forgeAdoption,
                              forkReorg,
                              leiosHeaderDetector,
                              followLog,
                              dumpDir,
                              forensics));
              batch.clear();
              continue;
            }
            inFlight--; // a final reply (Roll* / Done) for one in-flight request
            if (update instanceof ChainSyncMessage.RollForward rollForward) {
              cursorPositioned = true;
              BlockHeader header = BlockHeader.decode(rollForward.header());
              tip = Math.max(tip, rollForward.tip().blockNo());
              // FOLLOW-8: keep the watchdog's peer-ahead gate current with the peer's advertised
              // tip.
              peerBestBlockNo.set(tip);
              if (!header.isParsed()) {
                // An era bean does not parse (a legacy header near origin; never on a
                // Conway-snapshot
                // follow). Flush the parsed run we have and skip it. Conway AND Dijkstra (Leios
                // ranking blocks) are parsed and adopted — skipping Dijkstra here would silently
                // wedge
                // the follower at the Conway→Dijkstra hard fork (the magic-164 testnet forks at
                // epoch
                // 4). A batch may now mix Conway and Dijkstra; flushBatch validates each block by
                // its
                // own era, so a mixed run fetches and adopts correctly.
                blocksThisConnection +=
                    timedFlush(
                        fetchActiveSince,
                        () ->
                            flushBatch(
                                networkMagic,
                                chainDb,
                                blockFetch,
                                fetchTrace,
                                remote,
                                batch,
                                ledger,
                                mempool,
                                blockValidator,
                                headerMonitor,
                                forgeAdoption,
                                forkReorg,
                                leiosHeaderDetector,
                                followLog,
                                dumpDir,
                                forensics));
                batch.clear();
                continue;
              }
              received = header.blockNo();
              batch.add(new BufferedHeader(rollForward, header));
              emitNoticed(
                  networkMagic,
                  header,
                  rollForward.header().length); // bean.block.Noticed (live timeline)
              LocliTraceHookup.emit(
                  () ->
                      TraceEvents.downloadedHeader(
                          TraceEvents.peer(remote),
                          header.slot(),
                          LocliTraceHookup.hex(header.headerHash()),
                          header.blockNo()));
              com.zw3rk.bean.node.leios.LeiosIngestProbe.noticed(header); // off by default
              // WS97: the earliest safe point to start a closure prefetch — this header is
              // validated+extended but its BODY is not fetched until the buffered run flushes
              // (possibly many headers later), so a background prefetch started here beats the
              // apply-time trigger by the whole batching gap. hasLeiosHeaderExtension() is a cheap
              // two-array-header re-read; decodeHeaderAnnouncement then re-decodes the (small)
              // header fully only for a Dijkstra header that actually carries the 12-field
              // extension. Never throws; a miss here only ever costs "no head start" (the
              // apply-time trigger inside EbFoldingBlockSink's fold is unaffected either way).
              if (header.isDijkstra() && header.hasLeiosHeaderExtension()) {
                try {
                  EbFoldingBlockSink.Announced announced =
                      EbFoldingBlockSink.decodeHeaderAnnouncement(header.rawHeader());
                  if (announced != null) {
                    closurePrefetcher.schedule(announced.announceSlot(), announced.ebHash());
                  }
                } catch (RuntimeException prefetchBug) {
                  LOG.log(
                      System.Logger.Level.WARNING,
                      "⚠️ Leios header-time closure prefetch scheduling threw (ignored — the"
                          + " apply-time trigger still runs): "
                          + prefetchBug);
                }
              }
              // PERF-1: flush the moment this header reaches the peer's advertised tip, not on the
              // NEXT reply. At the live edge there is no batching benefit, and deferring the fetch
              // to
              // the following AwaitReply costs a full extra RTT (50-250 ms to a fly anycast) before
              // the tip block is even fetched — so every block adopted at tip would pay it. This
              // mirrors MultiPeerFollower's reachedPeerTip flush (requestNext absorbs AwaitReply,
              // so
              // the RollForward's advertised tip is the only "caught up" signal this loop gets).
              long peerTipSlot = rollForward.tip().point().slotNo();
              if (shouldFlushAfterRollForward(
                  batch.size(), chargedBatchBytes(batch), header.slot(), peerTipSlot)) {
                blocksThisConnection +=
                    timedFlush(
                        fetchActiveSince,
                        () ->
                            flushBatch(
                                networkMagic,
                                chainDb,
                                blockFetch,
                                fetchTrace,
                                remote,
                                batch,
                                ledger,
                                mempool,
                                blockValidator,
                                headerMonitor,
                                forgeAdoption,
                                forkReorg,
                                leiosHeaderDetector,
                                followLog,
                                dumpDir,
                                forensics));
                batch.clear();
              }
            } else if (update instanceof ChainSyncMessage.RollBackward rollBackward) {
              // A-HIGH-05 / CON24-1: fail closed BEFORE mutating the chain store or the ledger
              // when the header monitor cannot rewind to the rollback point (its state there is
              // no longer retained). Rolling back first and asking the monitor after would
              // leave the ChainDb and the ledger rewound while the header state still carries
              // the rolled-off blocks — a desync no reconnect heals.
              guardHeaderStateRewindable(headerMonitor, rollBackward.point());
              // A reorg abandons the buffered (not-yet-adopted) blocks — they were on the old fork,
              // so
              // discard them WITHOUT adopting; the remaining in-flight requests deliver the new
              // fork.
              // Only the already-stored chain is rolled back.
              batch.clear();
              forkReorg.reset(); // the peer re-anchored us — any buffered competing branch is stale
              if (cursorPositioned) {
                // N2N-10: roll the ledger back ONLY if the ChainDb rollback succeeded. Otherwise
                // (a point the ChainDb refuses — unknown, or below the settled chain) the two
                // stores
                // would desync: ChainDb stays put while the UTxO rewinds. A refused rollback is a
                // reorg deeper than we can serve, so reconnect and resync from a known point rather
                // than leave the stores inconsistent.
                long tipBeforeRollback = chainDb.tip().map(b -> b.blockNo()).orElse(-1L);
                boolean rolled = rollBackTo(chainDb, rollBackward.point());
                if (rollbackRefused(rolled, rollBackward.point(), chainDb.tip().isEmpty())) {
                  throw new ProtocolException(
                      "peer rolled back to a point the chain DB cannot reach ("
                          + rollBackward.point()
                          + ") — resyncing");
                }
                // A-HIGH-05: rewind the Praos HEADER state with the other two stores. The monitor's
                // η/opcert state is what the producer forges with (liveEpochNonce); leaving it at
                // the rolled-off tip kept those blocks' VRF contributions in the nonces AND made
                // check()'s forward-only guard skip the replacement branch's headers entirely (they
                // sit at or below the old tip slot) — a silently wrong η and leadership schedule.
                //
                // S4b follow-up (fold-l0): the rewind runs BEFORE the ledger rollback, so the tip
                // the rollback publishes already carries the rewound η — otherwise the adopted
                // tip would name the pre-rewind η until the next adoption (the forge's η arm reads
                // tip().epochNonceFor). If the rewind throws, the ledger is still rolled back
                // below, so the stores stay mutually consistent for the resync, exactly as before.
                if (rolled) {
                  try {
                    rewindHeaderStateOnRollback(headerMonitor, rollBackward.point());
                    // A-MED-14: the rolled-off blocks are no longer canonical, so un-observe
                    // their Leios header format — else a reorged-away run of 12-field headers
                    // keeps the detector's v2 verdict latched and the producer forges
                    // born-orphan headers.
                    rollbackAdoptedHeaderFormat(
                        leiosHeaderDetector,
                        tipBeforeRollback - chainDb.tip().map(b -> b.blockNo()).orElse(-1L));
                  } catch (RuntimeException rewindFailed) {
                    // Fable R2 nit: catch RuntimeException, not just the declared
                    // ProtocolException, so an unchecked throw from the rewind or the
                    // detector rollback still leaves the stores mutually consistent
                    // (both non-throwing by inspection; this makes the "exactly as
                    // before" claim literally true).
                    if (ledger != null && !rollBackward.point().isOrigin()) {
                      ledger.rollbackTo(
                          new LedgerPoint(
                              rollBackward.point().slotNo(), rollBackward.point().hash()));
                    }
                    throw rewindFailed;
                  }
                }
                if (rolled && ledger != null && !rollBackward.point().isOrigin()) {
                  ledger.rollbackTo(
                      new LedgerPoint(rollBackward.point().slotNo(), rollBackward.point().hash()));
                }
                // Re-sync the window to the rolled-back tip so it does not request past it.
                received = chainDb.tip().map(b -> b.blockNo()).orElse(received);
              } else {
                cursorPositioned =
                    true; // initial cursor positioning at our resume point (not a reorg)
              }
            } else if (update instanceof ChainSyncMessage.Done) {
              // Clean termination: adopt any buffered run (validly rolled forward), then reconnect.
              blocksThisConnection +=
                  timedFlush(
                      fetchActiveSince,
                      () ->
                          flushBatch(
                              networkMagic,
                              chainDb,
                              blockFetch,
                              fetchTrace,
                              remote,
                              batch,
                              ledger,
                              mempool,
                              blockValidator,
                              headerMonitor,
                              forgeAdoption,
                              forkReorg,
                              leiosHeaderDetector,
                              followLog,
                              dumpDir,
                              forensics));
              batch.clear();
              break; // server terminated ChainSync cleanly — leave the loop and reconnect
            }
          }
        } catch (RuntimeException disconnect) {
          if (!running.getAsBoolean()) {
            return; // graceful shutdown
          }
          // WS81 item 3: a storage failure (adopting into the chain store or the ledger) is
          // node-wide, not a reason to reconnect (upstream Node/RethrowPolicy.hs:55-90).
          NodeFatal.failIfNodeWide("single-peer follow of " + peerId, disconnect);
          if (disconnect instanceof FetchedBodyRejected rejected) {
            // WS81 item 1: a peer's body failed its check — a per-connection failure, counted and
            // logged with the peer. The try-with-resources has already closed the connection.
            PeerThreadFailures.connectionFailed(
                FETCHED_BODY_CHECK_ROLE, peerId, rejected.getCause(), () -> {});
          }
          // Per-connection summary + the drop cause. The block count + uptime show whether the
          // connection made forward progress before dropping (it should, post
          // resume-from-live-point
          // fix) and how long the peer kept us — a short-lived connection that carried many blocks
          // points at a relay rate-limit / connection cap; the mux ingress log above carries the
          // concrete socket cause (reset / broken pipe / EOF).
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "node follower connection ended after %d ms / %d block(s) this connection;"
                      + " reconnecting in %d ms: %s",
                  (System.nanoTime() - connStartNanos) / 1_000_000L,
                  blocksThisConnection,
                  reconnectBackoffMillis,
                  disconnect),
              disconnect); // full trace for an unexpected (non-drop) failure
          reconnectBackoff(reconnectBackoffMillis, running); // transient failure: back off
        } finally {
          // #124: end the stall watchdog with the connection (the mux is now closed) so it never
          // force-closes the NEXT connection's mux. The watchdog also self-exits on
          // !mux.isClosed(),
          // but the interrupt makes it prompt (it may be parked in its sample sleep).
          connectionAlive.set(false);
          if (followWatchdog != null) {
            followWatchdog.interrupt();
          }
        }
      }
    } finally {
      // PERF-14: deterministic final flush + join of the follow-log drain on any exit path.
      followLog.close();
    }
  }

  /**
   * A rolled-forward header buffered for a batched BlockFetch: the chain-sync message + its header.
   */
  private record BufferedHeader(ChainSyncMessage.RollForward rollForward, BlockHeader header) {
    Point point() {
      return Point.at(header.slot(), header.headerHash());
    }
  }

  /**
   * PERF-1: whether the buffered run should be fetched + adopted <b>immediately</b> after buffering
   * this header, rather than deferred to the next chain-sync reply. True when the run is full (the
   * {@link #FETCH_BATCH_BLOCKS} throughput cap, the bulk-catch-up lever) OR the header has reached
   * the peer's advertised tip ({@code headerSlot >= peerTipSlot}).
   *
   * <p>At the tip there is no batching benefit and deferring the flush to the following {@code
   * AwaitReply} adds a full RTT before the tip block is fetched — the dormant-fallback latency this
   * fixes. Mirrors {@code MultiPeerFollower}'s {@code reachedPeerTip} flush so the single-peer
   * fallback tracks the live edge block-by-block, exactly like the multi-peer path.
   */
  static boolean shouldFlushAfterRollForward(int bufferedCount, long headerSlot, long peerTipSlot) {
    return shouldFlushAfterRollForward(bufferedCount, 0L, headerSlot, peerTipSlot);
  }

  /**
   * A-MED-07: as {@link #shouldFlushAfterRollForward(int, long, long)}, with the run also bounded
   * by its <b>charged body bytes</b> — the cap that actually keeps one batch fetchable.
   *
   * <p>The count cap alone assumes small blocks. 32 heavy (Leios) blocks are tens of MB, so one
   * batch fetch legitimately runs longer than the 12 s stall window and the peer-ahead-armed
   * watchdog force-closed the mux mid-fetch on EVERY connection — the tip never advanced, so the
   * follow made zero progress forever until the operator overrode {@code
   * -Dcardano.bean.follow.stall.millis}. The multi-peer path has been byte-capped since #184b
   * ({@code ChainDbReorgExecutor.maxAdoptBytes}); this brings the single-peer {@code --target} path
   * (the one a live producer follows on) to the same bound, with the same treatment of an
   * under-declaring header (see {@link #chargedBodyBytes}).
   *
   * @param bufferedChargedBytes the buffered run's charged body bytes ({@link #chargedBatchBytes})
   */
  static boolean shouldFlushAfterRollForward(
      int bufferedCount, long bufferedChargedBytes, long headerSlot, long peerTipSlot) {
    return bufferedCount >= FETCH_BATCH_BLOCKS
        || bufferedChargedBytes >= MAX_FETCH_BATCH_BYTES
        || headerSlot >= peerTipSlot;
  }

  /**
   * A-MED-07: the byte size charged to the batch budget for one buffered header — its declared body
   * size, or {@link #UNKNOWN_BODY_NOMINAL_BYTES} when it declares none. A Leios ranking-block
   * header declares {@code block_body_size ≈ 0} (its tx body is empty; the txs live in Endorser
   * Blocks) while the fetched payload is large, so a purely declared-byte cap would be inert on
   * exactly the network whose blocks are heavy — the #184b lesson, applied here.
   */
  static long chargedBodyBytes(BlockHeader header) {
    return header.bodySize() > 0 ? header.bodySize() : UNKNOWN_BODY_NOMINAL_BYTES;
  }

  /** A-MED-07: the buffered run's charged body bytes (see {@link #chargedBodyBytes}). */
  private static long chargedBatchBytes(List<BufferedHeader> batch) {
    long charged = 0;
    for (BufferedHeader bh : batch) {
      charged += chargedBodyBytes(bh.header());
    }
    return charged;
  }

  /**
   * A-MED-07: run one batch flush with the fetch-activity clock stamped, so the stall watchdog can
   * tell "a body fetch is transferring" from "ChainSync is frozen". Always cleared, so a failed
   * fetch cannot leave the watchdog suppressed.
   */
  private static int timedFlush(AtomicLong fetchActiveSince, java.util.function.IntSupplier flush) {
    fetchActiveSince.set(System.currentTimeMillis());
    try {
      return flush.getAsInt();
    } finally {
      fetchActiveSince.set(0L);
    }
  }

  /**
   * A-MED-07: whether a batch body-fetch is in flight and still inside its own budget — in which
   * case the tip-freeze watchdog must NOT fire, because the frozen tip is a fetch in progress
   * rather than the keepalive-masked ChainSync freeze the watchdog exists to break. A fetch that
   * exceeds the budget is no longer credited as progress, so a genuinely hung BlockFetch is still
   * broken (well inside the 135 s mux backstop). {@code fetchActiveSinceMillis == 0} means no fetch
   * in flight.
   */
  static boolean fetchProgressing(
      long fetchActiveSinceMillis, long nowMillis, long fetchStallMillis) {
    return fetchActiveSinceMillis > 0 && nowMillis - fetchActiveSinceMillis <= fetchStallMillis;
  }

  /**
   * PERF-14: emit the per-adopted-block "followed block" line through {@code followLog} instead of
   * a synchronous {@code System.out.printf} on the follow thread. The primitives are captured on
   * the follow thread (cheap); only the format + flush I/O runs in the submitted task — the same
   * off-thread routing the forge path uses for its ⚒️/🎲 logs (#141/#165/#178). The drain is FIFO
   * single-consumer, so lines land in adoption order; {@link ForgeTelemetrySink#DIRECT} keeps the
   * exact synchronous behaviour for un-wired / test callers.
   */
  static void emitFollowedBlockLog(
      ForgeTelemetrySink followLog, long blockNo, long slot, int bytes) {
    followLog.submit(
        () ->
            LOG.log(
                System.Logger.Level.INFO,
                String.format("⛓  followed block %d at slot %d (%d bytes)", blockNo, slot, bytes)));
  }

  /** PERF-14: as {@link #emitFollowedBlockLog}, for the #170 single-peer reorg-adopt line. */
  static void emitReorgAdoptedLog(ForgeTelemetrySink followLog, long blockNo, long slot) {
    followLog.submit(
        () ->
            LOG.log(
                System.Logger.Level.INFO,
                String.format(
                    "⤳  reorg: adopted network block %d at slot %d off our forked tip (#170)",
                    blockNo, slot)));
  }

  /**
   * Fetch a buffered run of headers' blocks in ONE BlockFetch range request, then validate and
   * adopt each in chain order — collapsing N per-block round-trips into one (the catch-up
   * bottleneck once the connection stays up). Returns the number of blocks adopted (0 for an empty
   * run).
   *
   * <p>The whole run is fetched + integrity-checked (CONS-3) BEFORE any block is adopted, with the
   * range re-fetched up to {@link #BLOCK_FETCH_ATTEMPTS} times on a corrupt/short reply — so a
   * mid-run corrupt block never leaves a partially-adopted batch. Then, per block in order: CONS-1
   * header validation (monitor; on the unwrapped {@code header.rawHeader()}), then adopt (CONS-2 +
   * persist + apply + mempool, storing the ns8-wrapped chain-sync header verbatim). CONS-1 runs
   * here, not while buffering, so a discarded reorg run leaves the monitor's nonce untouched; so
   * does a block the empty chain store refuses as its first ({@link #checkHeaderThenAdopt}). On a
   * persistent corrupt block (dumped for diagnosis) or a count mismatch it throws — the follow loop
   * reconnects and re-fetches (cheap, post keep-alive + resume-from-live-point).
   */
  private static int flushBatch(
      // A5 of the de-static plan: the dimension the JFR bean.block.* events emitted below are
      // attributed to (see BlockEvents.networkMagic).
      long networkMagic,
      ChainDb chainDb,
      BlockFetchClient blockFetch,
      LocliBlockFetchTrace.Observer fetchTrace,
      String remote,
      List<BufferedHeader> batch,
      BlockSink ledger,
      Mempool mempool,
      BlockValidator blockValidator,
      HeaderMonitor headerMonitor,
      ForgeAdoptionTracker forgeAdoption,
      // #170: single-peer fork-choice. Null off the --target path (multi-peer follow is untouched);
      // when present, a followed block that forks below our tip is buffered + reorged onto once the
      // network branch is strictly longer, instead of being skipped (the #114 orphan strand).
      SinglePeerForkReorg forkReorg,
      // #168 (LX2): the network header-format detector, fed each canonical adopt below (null ⇒
      // off).
      LeiosHeaderFormatDetector leiosHeaderDetector,
      // PERF-14: the async drain the per-adopted-block follow log is routed through, off the follow
      // thread (never a synchronous System.out.printf per block). DIRECT for un-wired/test callers.
      ForgeTelemetrySink followLog,
      // CLEAN-3: where a corrupt-block dump is written (honours --db-dir via FollowParams#dumpDir).
      Path dumpDir,
      // WS64: wedge forensics for an enforced block-path rejection — see recordBlockRejection.
      RejectedBlockForensics forensics) {
    if (batch.isEmpty()) {
      return 0;
    }
    Point from = batch.get(0).point();
    Point to = batch.get(batch.size() - 1).point();
    for (BufferedHeader bh : batch) {
      emitRequested(
          networkMagic, bh.header()); // bean.block.Requested (one per block in the fetched run)
    }
    // Snapshot storage before the attempt loop. A retry must not treat a hash this loop has not
    // yet adopted as already stored, and the head check suppresses only the request line.
    // BlockProp.hs: a request or a completion for a forged hash replaces the forger record, so a
    // hash this process forged counts as stored even after it leaves the volatile chain.
    boolean[] alreadyStored = new boolean[batch.size()];
    List<BlockHeader> headers = new ArrayList<>(batch.size());
    for (int i = 0; i < batch.size(); i++) {
      BufferedHeader bh = batch.get(i);
      headers.add(bh.header());
      byte[] hash = bh.point().hash();
      alreadyStored[i] = chainDb.get(hash).isPresent() || LocliForgedHashes.contains(hash);
    }
    boolean headAlreadyStored = alreadyStored[alreadyStored.length - 1];
    List<DecodedBlock> decoded = null;
    RuntimeException lastError = null;
    Point badPoint = null;
    byte[] badRaw = null;
    try {
      // Outside the attempt loop: a later retry must not complete an index that already emitted.
      boolean[] emitted = new boolean[batch.size()];
      for (int attempt = 1; attempt <= BLOCK_FETCH_ATTEMPTS && decoded == null; attempt++) {
        fetchTrace.arm(headers, headAlreadyStored, remote);
        // R4-S5-1: pass the known batch size, not the slot span — a batch containing a Byron EBB
        // holds more blocks than slots (the EBB shares its successor's slot), which the slot-span
        // heuristic would trip on.
        List<FetchedBlock> detailed = blockFetch.fetchRangeDetailed(from, to, batch.size());
        if (detailed == null) {
          lastError = new ProtocolException("block-fetch returned no batch");
          continue;
        }
        if (detailed.size() != batch.size()) {
          lastError =
              new ProtocolException(
                  "block-fetch returned "
                      + detailed.size()
                      + " block(s) for a range of "
                      + batch.size()
                      + " header(s)");
          continue; // short/empty reply — re-fetch the range
        }
        List<byte[]> blocks = new ArrayList<>(detailed.size());
        Instant[] arrived = new Instant[detailed.size()];
        for (int i = 0; i < detailed.size(); i++) {
          FetchedBlock fetched = detailed.get(i);
          blocks.add(fetched.bytes());
          arrived[i] = fetched.arrivedAt();
        }
        List<DecodedBlock> out = new ArrayList<>(batch.size());
        boolean clean = true;
        for (int i = 0; i < batch.size() && clean; i++) {
          BufferedHeader bh = batch.get(i);
          try {
            // F-TARGETSIZE: pass the live ceiling, as the multi-peer path already does.
            DecodedBlock checkedBlock =
                fetchedBodyCheck.check(
                    networkMagic, blocks.get(i), bh.header(), bh.point(), blockValidator);
            // Plan item 3: the body is hash-verified and not yet adopted. Fire-and-forget.
            PendingParentOffers.offerFetched(chainDb, bh.header(), checkedBlock.view());
            out.add(checkedBlock);
            if (!emitted[i]) {
              // Locli keeps the first completion's envelope time. Emit this passing body now.
              LocliBlockFetchTrace.completed(bh.header(), arrived[i], remote, alreadyStored[i]);
              emitted[i] = true;
            }
          } catch (RuntimeException corrupt) {
            lastError = corrupt; // a corrupt block in the run — re-fetch the whole range
            badPoint = bh.point();
            badRaw = blocks.get(i);
            clean = false;
          } catch (Error checkFailed) {
            // WS81 item 1: the body check is per-connection work (upstream: the BlockFetch client,
            // Client.hs:257-258). An Error in it ends this peer's connection at once — the follow
            // loop counts it and reconnects — instead of escaping the follow, which halts the node.
            throw new FetchedBodyRejected(
                "block-fetch body check failed at " + bh.point() + ": " + checkFailed, checkFailed);
          }
        }
        if (clean) {
          decoded = out; // every block decoded + matched its header hash (CONS-3)
        }
      }
    } finally {
      fetchTrace.disarm();
    }
    if (decoded == null) {
      if (badRaw != null) { // a decode gap (not a transient short reply) — dump it for diagnosis
        LOG.log(
            System.Logger.Level.WARNING,
            "batch block decode failed at "
                + badPoint
                + " after "
                + BLOCK_FETCH_ATTEMPTS
                + " attempts:",
            lastError);
        dumpBadBlock(dumpDir, badPoint, badRaw);
      }
      String failed =
          "batch BlockFetch ["
              + from
              + ".."
              + to
              + "] failed after "
              + BLOCK_FETCH_ATTEMPTS
              + " attempts: "
              + (lastError != null ? lastError.getMessage() : "unknown");
      // WS81: a body that failed its check ends the connection counted (FetchedBodyRejected); a
      // reply that only came up short stays a plain protocol failure.
      throw badRaw != null
          ? new FetchedBodyRejected(failed, lastError)
          : new ProtocolException(failed);
    }
    for (int i = 0; i < batch.size(); i++) {
      BufferedHeader bh = batch.get(i);
      BlockHeader hdr = bh.header();
      // PERF-ALLOC-R3-06: headerHash() re-hashes on every call — reuse one hash per header.
      byte[] headerHash = bh.point().hash();
      byte[] storedHeaderBytes = bh.rollForward().header();
      // Route by linkage (#170). A block that extends our current tip — or is already in our chain
      // (the snapshot-ahead re-follow) — adopts normally. A block that forks BELOW our tip (we, a
      // producer, forged onto our own tip and lost the height race, so the network's chain diverges
      // at our forge's parent) does NOT link; instead of skipping it (the pre-#170 strand — bean
      // stuck on its private fork forever) it feeds the single-peer reorg buffer, which switches us
      // onto the network branch once that branch is strictly longer. The reorg is single-peer only
      // (forkReorg is null off the --target path), so the multi-peer follow is untouched.
      boolean routeNormal =
          forkReorg == null
              || extendsCurrentTip(chainDb, hdr.prevHash())
              || chainDb.get(headerHash).isPresent();
      if (routeNormal) {
        // WS64: a header (CONS-1) or ledger (CONS-2 — phase-1/phase-2/L-SDH) rejection here used to
        // propagate straight to the connection-level `catch (RuntimeException disconnect)` far
        // below, which logs an opaque "connection ended ... reconnecting" line indistinguishable
        // from an ordinary network blip — so a canonical block bean wrongly refuses (the #156 wedge
        // class) retried silently and forever, with no operator-visible REJECT line, no saved
        // evidence and no counter. Recognise the two rejection exception types HERE, where the
        // block's header/raw bytes are still in scope, before they reach that generic catch; then
        // rethrow UNCHANGED so the existing reconnect-and-retry behaviour (and every test of it) is
        // untouched.
        DecodedBlock fetched = decoded.get(i);
        try {
          checkHeaderThenAdopt(
              chainDb,
              hdr,
              headerMonitor,
              () ->
                  adoptDecodedBlock(
                      networkMagic,
                      chainDb,
                      ledger,
                      mempool,
                      blockValidator,
                      storedHeaderBytes,
                      fetched,
                      StageTimer.NOOP));
        } catch (ValidationException | HeaderValidationException rejected) {
          recordBlockRejection(forensics, blockValidator, hdr, fetched, rejected);
          throw rejected;
        }
        // #168 (LX2): this block just became bean's canonical tip — record its Dijkstra Leios
        // header format so a producer in AUTO mode can auto-switch its forge once the network
        // moves.
        observeAdoptedHeaderFormat(leiosHeaderDetector, hdr);
        if (forkReorg != null) {
          forkReorg.reset(); // forward progress on our own chain — drop any competing branch
        }
        // PERF-14: route the per-block follow log off the follow thread. The primitives are read
        // here (cheap); only the format+flush I/O runs in the drain, in adoption order (FIFO).
        emitFollowedBlockLog(
            followLog, hdr.blockNo(), hdr.slot(), decoded.get(i).view().raw().length);
      } else {
        // Fork below our tip: buffer it and reorg onto the longer network branch (#170).
        SinglePeerForkReorg.Result r =
            forkReorg.offer(forkBlockFrom(decoded.get(i), storedHeaderBytes), hdr);
        if (r == SinglePeerForkReorg.Result.SWITCHED) {
          // The reorg switched the ChainDb + re-folded the sink (UTxO + CertState) along the
          // branch;
          // refresh the mempool against the now-advanced live UTxO at the new tip (drop confirmed /
          // now-invalid txs).
          if (mempool != null) {
            mempool.setCurrentSlot(hdr.slot());
            mempool.revalidate();
          }
          // bean.block.Adopted for each switched-in block comes from the chain store's adoption
          // seam (FullNodeMain#openChainDb), not from here. Round 11 item 2: the
          // ChainDB.AddBlockEvent line was already emitted post-commit (ReorgCoordinator), so
          // there is nothing left to trace here.
          // #168 (LX2): the reorg made this network block canonical — observe its header format
          // too.
          // A-MED-14: it also rolled OUR blocks (the private fork this reorg escapes) off the
          // canonical chain. The reorg's depth is not observable here — SinglePeerForkReorg resets
          // its branch buffer inside the switch — so reset the detector's whole window:
          // over-dropping
          // only shifts in the conservative 10-field form, and the producer must re-earn the v2
          // verdict from genuinely canonical adopts.
          rollbackAdoptedHeaderFormat(leiosHeaderDetector, UNKNOWN_REORG_DEPTH);
          observeAdoptedHeaderFormat(leiosHeaderDetector, hdr);
          // PERF-14: the #170 reorg-adopt line also goes through the async drain, off-thread.
          emitReorgAdoptedLog(followLog, hdr.blockNo(), hdr.slot());
        }
      }
      // #114: feed the per-forge adoption verdict with this followed (network) block, matched by
      // hash. This fires even when the block did NOT link to our tip (we forged onto our own fork),
      // which is exactly when the sink is starved — so the verdict still sees the network outrun
      // our
      // orphaned forges (and now the reorg that adopts it). Telemetry only (exception-free).
      if (forgeAdoption != null) {
        forgeAdoption.onFollowed(hdr.slot(), headerHash);
      }
    }
    return batch.size();
  }

  /**
   * Enforce the stateless contextual extension rule before a HeaderMonitor/peer-validator can
   * advance rollback-able nonce/op-cert state. Re-delivery of an already stored block is
   * idempotent. The rule is inert while the owner gate is off.
   */
  static void validateContextBeforeHeaderState(
      ChainDb chainDb, BlockHeader header, Runnable statefulHeaderValidation) {
    validateContextBeforeHeaderState(
        chainDb, header, header.headerHash(), statefulHeaderValidation);
  }

  static void validateContextBeforeHeaderState(
      ChainDb chainDb, BlockHeader header, byte[] headerHash, Runnable statefulHeaderValidation) {
    if (chainDb.enforcesExactChainExtensions()
        && chainDb.get(headerHash).isEmpty()
        && !chainDb.acceptsExtension(header.blockNo(), header.slot(), header.prevHash())) {
      throw new ProtocolException(
          "header does not exactly extend the current chain: block "
              + header.blockNo()
              + " slot "
              + header.slot());
    }
    statefulHeaderValidation.run();
  }

  /**
   * Check one followed header against the live header state (CONS-1), then adopt its block, so that
   * the header state keeps the header only when the chain store took the block (D1).
   *
   * <p>The header check advances the nonces and the op-cert counters before the block reaches the
   * chain store, and the store has the last word on linkage: {@link #persistFollowedBlock} drops a
   * block that does not extend the chain. Upstream never evolves the nonces for such a block:
   * {@code prtlSeqChecks} (cardano-ledger a8202cd7f3, {@code
   * libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Prtcl.hs:227-238}) runs before
   * the transition that folds them, and a block that fails changes no state.
   *
   * <p>With a stored tip, {@link #flushBatch} sends here only a block that names that tip or is
   * already stored (its fork buffer takes the rest). With an empty store there is no tip to route
   * by, so any block arrives here, and the parent the store expects for its first block (the
   * snapshot point it was opened with) cannot be read from here. Whenever the header is fresh to
   * the store (HDR35-1 — not just for the first block), the header state is saved before the check
   * and put back when the store does not hold the block afterwards, whether adoption returned or
   * threw. Nothing else changes: the store's refusal stays silent unless exact chain-extension
   * enforcement is on.
   *
   * <p>Package-private for the regression.
   */
  static void checkHeaderThenAdopt(
      ChainDb chainDb, BlockHeader header, HeaderMonitor headerMonitor, Runnable adopt) {
    // HDR35-1: snapshot whenever this header is fresh to the store (unknown hash) — not just for
    // the first block of an empty store — so a refused or failed adoption cannot leave the
    // monitor evolved at a header the chain store never took.
    // PERF-ALLOC-R3-06: headerHash() re-hashes on every call — compute once per header.
    byte[] headerHash = header.headerHash();
    // Implausible slot (BEAN-AR-20260818-01 follow-up): HeaderMonitor#check skips such a header
    // with a bare `false` the follow discards, so the block would be adopted with η unevolved.
    // Refuse it here, before adoption, like upstream's peer-scoped envelope/in-future refusal
    // (a ProtocolException, never a HeaderMonitor throw: the monitor stays non-halting).
    if (headerMonitor != null && !headerMonitor.slotPlausible(header.slot())) {
      headerMonitor.noteImplausibleSlot();
      throw new ProtocolException(
          "header at implausible slot "
              + header.slot()
              + " refused before adoption (BEAN-AR-20260818-01)");
    }
    HeaderMonitor.SingleHeaderSnapshot before =
        headerMonitor != null && chainDb.get(headerHash).isEmpty()
            ? headerMonitor.snapshotSingleHeader()
            : null;
    try {
      validateContextBeforeHeaderState(
          chainDb,
          header,
          headerHash,
          headerMonitor == null
              ? () -> {}
              : () -> headerMonitor.check(header)); // CONS-1, after stateless context
      adopt.run();
    } finally {
      if (before != null && chainDb.get(headerHash).isEmpty()) {
        headerMonitor.restoreSingleHeader(before);
      }
    }
  }

  /**
   * #168 (LX2): feed the network header-format detector one canonical adopt. {@code twelveField} is
   * {@code true} iff {@code hdr} is a 12-field Dijkstra Leios header — a 10-field Dijkstra header,
   * a Conway header, or any other adopt is {@code false} (keeping a producer conservatively on the
   * 10-field forge). No-op when no detector is wired (a pure follower / the legacy overload).
   */
  private static void observeAdoptedHeaderFormat(
      LeiosHeaderFormatDetector detector, BlockHeader hdr) {
    if (detector != null) {
      detector.observe(hdr.isDijkstra() && hdr.hasLeiosHeaderExtension());
    }
  }

  /**
   * A-MED-14: a call site that knows a reorg dropped canonical blocks but cannot count them — reset
   * the detector's whole confirmation window (see {@link #rollbackAdoptedHeaderFormat}).
   */
  static final long UNKNOWN_REORG_DEPTH = -1L;

  /**
   * A-MED-14: un-observe the canonical adopts a rollback/reorg dropped, so the network-format
   * detector cannot keep a 12-field (v2) verdict latched from headers that are no longer on bean's
   * chain — which would make the producer forge born-orphan v2 headers a still-10-field canonical
   * chain rejects. Each {@code observe} records one adopted block on this path, so the
   * dropped-block count is the exact number of invalidated observations; {@link
   * #UNKNOWN_REORG_DEPTH} resets the whole window where the depth is not observable (over-dropping
   * only shifts in the conservative 10-field form). A non-positive count is a no-op, as is an
   * unwired detector.
   */
  static void rollbackAdoptedHeaderFormat(LeiosHeaderFormatDetector detector, long droppedBlocks) {
    if (detector == null) {
      return;
    }
    if (droppedBlocks == UNKNOWN_REORG_DEPTH) {
      detector.rollback(detector.window());
      return;
    }
    if (droppedBlocks > 0) {
      detector.rollback((int) Math.min(droppedBlocks, detector.window()));
    }
  }

  /** Whether {@code prevHash} names our current tip (or the store is empty — any block extends). */
  private static boolean extendsCurrentTip(ChainDb chainDb, byte[] prevHash) {
    Optional<ImmutableDb.StoredBlock> tip = chainDb.tip();
    return tip.isEmpty() || java.util.Arrays.equals(tip.get().hash(), prevHash);
  }

  /**
   * Build a {@link ReorgCoordinator.ForkBlock} from a decoded followed block — the chain-store form
   * (with the bare cardanoBlock body, {@code #6.24}-unwrapped like {@link #adoptDecodedBlock}), its
   * ledger point, and the raw block bytes — for a single-peer reorg (#170).
   */
  static ReorgCoordinator.ForkBlock forkBlockFrom(DecodedBlock decoded, byte[] storedHeaderBytes) {
    BlockView view = decoded.view();
    BlockHeader header = view.header();
    long slot = header.slot();
    byte[] bareBlock = BlockView.unwrapFetchedBlock(view.raw());
    byte[] headerHash = header.headerHash();
    ChainDb.Block block =
        new ChainDb.Block(
            header.blockNo(), slot, headerHash, header.prevHash(), storedHeaderBytes, bareBlock);
    return new ReorgCoordinator.ForkBlock(block, new LedgerPoint(slot, headerHash), bareBlock);
  }

  /**
   * A fetched block decoded once: the era/header/segment view plus its parsed transactions. Public
   * so the replay benchmark ({@code com.zw3rk.bean.node.bench}) can hand a corpus-decoded block to
   * {@link #adoptDecodedBlock}.
   */
  public record DecodedBlock(BlockView view, ConwayBlockBody body) {}

  /**
   * Adopt an already-decoded block: phase-1-validate it (CONS-2, when a validator is present), add
   * it to the chain store and apply it to the ledger (store-first, ledger-gated — see {@link
   * #persistFollowedBlock}), then prune and revalidate the mempool. The block is decoded by the
   * caller and passed in, so this path never re-decodes it. Each stage's wall-clock is attributed
   * to {@code timer} ({@link StageTimer#NOOP} in production, a recorder in the replay benchmark).
   *
   * <p>{@code storedHeaderBytes} is what the chain store keeps as the block's header — the
   * ns8-wrapped chain-sync header on the live path (served downstream verbatim). Public so the
   * replay benchmark can drive adoption from a corpus with no network (the rule-0 measurement
   * harness, lode/plan/sync-measurement-harness.md).
   *
   * <p>A5 of the de-static plan: attributes the emitted JFR events to network magic {@code 0}
   * (unattributed) — every existing caller of this overload (tests, and the pre-A5 shape of this
   * method) has no network in scope. The live follow path uses the 8-arg overload below, which
   * knows its own magic.
   */
  public static void adoptDecodedBlock(
      ChainDb chainDb,
      BlockSink ledger,
      Mempool mempool,
      BlockValidator blockValidator,
      byte[] storedHeaderBytes,
      DecodedBlock decoded,
      StageTimer timer) {
    adoptDecodedBlock(
        0L, chainDb, ledger, mempool, blockValidator, storedHeaderBytes, decoded, timer);
  }

  /**
   * As above, attributing the emitted {@code bean.block.Validated} event to {@code networkMagic}
   * (A5 of the de-static plan; see {@link com.zw3rk.bean.node.perf.jfr.BlockEvents#networkMagic}).
   * {@code bean.block.Adopted} is not emitted here: the chain store's adoption seam emits it, with
   * the store's own network ({@link FullNodeMain#openChainDb}).
   */
  public static void adoptDecodedBlock(
      long networkMagic,
      ChainDb chainDb,
      BlockSink ledger,
      Mempool mempool,
      BlockValidator blockValidator,
      byte[] storedHeaderBytes,
      DecodedBlock decoded,
      StageTimer timer) {
    BlockView view = decoded.view();
    ConwayBlockBody body = decoded.body();
    BlockHeader header = view.header();
    long slot = header.slot();
    // CONS-2: phase-1-validate against the live UTxO (state at the parent) BEFORE applying. In
    // monitor mode a divergence is logged and adoption proceeds; in enforce mode check() throws,
    // so the block is not persisted and the follower re-fetches.
    // PERF-ALLOC-R3-06: headerHash() re-hashes on every call — compute once per block.
    byte[] headerHash = header.headerHash();
    if (blockValidator != null) {
      // Block lambda (void) so this binds the Runnable overload, not Supplier — check() returns a
      // boolean we intentionally discard here (enforce mode signals via a thrown exception).
      timer.time(
          StageTimer.Stage.WITNESS_VERIFY,
          () -> {
            // WS64 item 1: pass the header hash so an enforce-mode rejection's structured message
            // can name the block (not only its slot).
            blockValidator.check(slot, headerHash, body);
          });
      emitValidated(networkMagic, header); // bean.block.Validated (CONS-2 ran)
    }
    // Store the BARE cardanoBlock arm — view.raw() still carries BlockFetch's #6.24(...) wrapper,
    // and
    // re-serving that verbatim double-wraps the block (the relay re-served-followed-block desync,
    // task #89). Unwrap once so the stored body matches the forge path; BlockFetch.block() adds the
    // single protocol wrapper back on re-serve.
    byte[] bareBlock = BlockView.unwrapFetchedBlock(view.raw());
    ChainDb.Block block =
        new ChainDb.Block(
            header.blockNo(), slot, headerHash, header.prevHash(), storedHeaderBytes, bareBlock);
    boolean newlyLinked =
        persistFollowedBlock(
            chainDb, ledger, new LedgerPoint(slot, headerHash), block, bareBlock, timer);
    if (newlyLinked) {
      traceForwardAdopt(header);
    }
    if (mempool != null) {
      timer.time(
          StageTimer.Stage.MEMPOOL,
          () -> {
            // Advance the mempool's notion of "now" so validity-interval admission (TX-4) rejects
            // expired transactions, then drop the transactions this block confirmed.
            mempool.setCurrentSlot(slot);
            pruneMempool(mempool, body, slot);
            // Re-validate the remaining mempool against the now-advanced live UTxO (POOL-1/POOL-4):
            // drop any tx whose inputs this block spent (so we stop re-diffusing it), and rebuild
            // the working overlay so it stays bounded by the current mempool.
            mempool.revalidate();
          });
    }
    // bean.block.Adopted is emitted by the chain store's adoption seam when persistFollowedBlock
    // links the block (FullNodeMain#openChainDb installs it), once for every adoption path.
  }

  // --- bean.block.* JFR emission (live-performance framework A3). Each guards on
  // shouldCommit() so it is a cheap volatile read (no field writes, no String alloc) when no
  // recording is active — the §9 no-recording invariant. Announced (downstream serving) is wired
  // separately with the cluster work (D10), where the serving path's module placement is settled.
  private static void emitNoticed(long networkMagic, BlockHeader header, int headerBytes) {
    BlockEvents.Noticed ev = new BlockEvents.Noticed();
    if (ev.shouldCommit()) {
      ev.blockHash = java.util.HexFormat.of().formatHex(header.headerHash());
      ev.slot = header.slot();
      ev.blockNo = header.blockNo();
      ev.headerBytes = headerBytes;
      ev.networkMagic = networkMagic;
      ev.commit();
    }
  }

  private static void emitRequested(long networkMagic, BlockHeader header) {
    BlockEvents.Requested ev = new BlockEvents.Requested();
    if (ev.shouldCommit()) {
      ev.blockHash = java.util.HexFormat.of().formatHex(header.headerHash());
      ev.slot = header.slot();
      ev.networkMagic = networkMagic;
      ev.commit();
    }
  }

  private static void emitFetched(long networkMagic, BlockView view, int blockBytes) {
    BlockEvents.Fetched ev = new BlockEvents.Fetched();
    if (ev.shouldCommit()) {
      ev.blockHash = java.util.HexFormat.of().formatHex(view.headerHash());
      ev.slot = view.header().slot();
      ev.blockBytes = blockBytes;
      ev.networkMagic = networkMagic;
      ev.commit();
    }
  }

  private static void emitValidated(long networkMagic, BlockHeader header) {
    BlockEvents.Validated ev = new BlockEvents.Validated();
    if (ev.shouldCommit()) {
      ev.blockHash = java.util.HexFormat.of().formatHex(header.headerHash());
      ev.validateMode = "check";
      ev.networkMagic = networkMagic;
      ev.commit();
    }
  }

  /**
   * Drop from the mempool the transactions confirmed by an adopted block (matched by tx id).
   * Without this, admitted transactions sit in the mempool forever, tombstoning their inputs — so a
   * wallet that re-selects an already-spent UTxO is told "input not found" on every retry.
   */
  static void pruneMempool(Mempool mempool, ConwayBlockBody body, long slot) {
    List<byte[]> ids = new ArrayList<>(body.transactions().size());
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      ids.add(bt.tx().txId());
    }
    // H1 (count only): the single-peer path feeds the phase-2 differential too (no EB closures).
    MempoolParamShadow.observeIncluded(slot, body, List.of());
    // The confirming block's own slot, not the judged slot (tip+1): a rollback to this block then
    // keeps its txs drained instead of re-admitting them.
    mempool.remove(ids, slot);
  }

  /** Block-fetch retry budget for one block when the bearer returns corrupt/truncated bytes. */
  private static final int BLOCK_FETCH_ATTEMPTS = 3;

  /** WS81: the per-connection role a fetched body that fails its check is counted under. */
  static final String FETCHED_BODY_CHECK_ROLE = MultiPeerFollower.FETCHED_BODY_CHECK_ROLE;

  /**
   * WS81 item 1 (owner decision 2026-10-01): a peer's fetched body failed its check — by an {@link
   * Error} raised in the check, or by an exception on every one of the {@link
   * #BLOCK_FETCH_ATTEMPTS} fetches of the run. As upstream, where the BlockFetch client throws on a
   * body that does not match its header and only that peer's connection ends ({@code
   * ouroboros-network-1.2.0.0} {@code ouroboros-network/lib/Ouroboros/Network/BlockFetch/Client.hs:
   * 257-258}), it ends this connection: the follow loop counts it under {@link
   * #FETCHED_BODY_CHECK_ROLE}, logs it with the peer, and reconnects. It is a {@link
   * ProtocolException}, so every existing handler of a failed fetch treats it as before; before
   * WS81 an Error in the check escaped the follow on {@code main}, which halts the node (WS78).
   */
  static final class FetchedBodyRejected extends ProtocolException {
    FetchedBodyRejected(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * The fetch boundary's check of one fetched body against the header that named it ({@link
   * #validateFetchedBlock(long, byte[], BlockHeader, Point, BlockValidator)}: CONS-3, AR4-02,
   * D-BSIZE, H-06).
   */
  @FunctionalInterface
  interface FetchedBodyCheck {
    DecodedBlock check(
        long networkMagic,
        byte[] raw,
        BlockHeader expectedHeader,
        Point point,
        BlockValidator blockValidator);
  }

  private static final FetchedBodyCheck PRODUCTION_BODY_CHECK = NodeFollower::validateFetchedBlock;

  /**
   * WS81 test seam: the check {@link #flushBatch} runs on each fetched body. Always {@link
   * #PRODUCTION_BODY_CHECK} outside a test; a test swaps it with {@link
   * #useFetchedBodyCheckForTest} to raise a failure inside the check and restores it after.
   */
  private static volatile FetchedBodyCheck fetchedBodyCheck = PRODUCTION_BODY_CHECK;

  /**
   * Swap the fetched-body check (WS81 test seam). {@code null} restores the production check.
   *
   * @return the previous check, for the test to restore
   */
  static FetchedBodyCheck useFetchedBodyCheckForTest(FetchedBodyCheck check) {
    FetchedBodyCheck previous = fetchedBodyCheck;
    fetchedBodyCheck = check == null ? PRODUCTION_BODY_CHECK : check;
    return previous;
  }

  /**
   * How many rolled-forward headers to buffer before fetching their blocks in ONE BlockFetch range
   * request (instead of one round-trip per block). During catch-up this is the throughput lever —
   * the point-to-point fetch was the bottleneck once the connection stayed up. At the tip a partial
   * run is flushed immediately (no batching benefit, but no added latency). 32 keeps the in-flight
   * batch small (a few MB of block bytes) while collapsing 32 round-trips into one.
   */
  private static final int FETCH_BATCH_BLOCKS = 32;

  /**
   * How many {@code MsgRequestNext} to keep in flight during catch-up (pipelined chain-sync, perf
   * plan T1.2). The synchronous one-round-trip-per-header request was the catch-up bottleneck
   * (latency-bound: ~263 ms RTT/header on Preview, not bandwidth). Sending a window ahead amortises
   * the RTT over the window — cardano-node uses 200/300. 100 (≥ {@link #FETCH_BATCH_BLOCKS} so the
   * pipeline stays full while runs are batch-fetched) is a conservative depth; the window is capped
   * by the distance to the peer's tip, so it never over-requests past the tip into an AwaitReply.
   */
  private static final int PIPELINE_DEPTH = 100;

  /**
   * Validate a fetched block before it may enter the ChainDb / UTxO. It must decode, be a Conway
   * block, carry the requested header hash, <b>and</b> its body must hash to the {@code
   * block_body_hash} the header commits to. The body-hash check is essential (CONS-3): the
   * header-hash check alone proves only that the header is the announced one — a malicious peer can
   * keep that header and serve a <em>different</em> body, which would otherwise be applied to our
   * UTxO. Throws {@link ProtocolException} on any failure. Package-private for unit testing.
   */
  static DecodedBlock validateFetchedBlock(byte[] raw, byte[] expectedHeaderHash, Point point) {
    return validateFetchedBlock(
        raw, expectedHeaderHash, point, StrictWireValidation.enforcementConfigured());
  }

  /** Test/config seam for the independently owner-gated H-06 raw-wire posture. */
  static DecodedBlock validateFetchedBlock(
      byte[] raw, byte[] expectedHeaderHash, Point point, boolean strictWireEnforce) {
    BlockView view = BlockView.decode(raw);
    if (!view.isParsed()) {
      // An era bean does not parse (Byron..Babbage backward, or a future arm). Conway and Dijkstra
      // (Leios ranking blocks) are both adopted — skipping Dijkstra here would silently wedge a
      // follower at the Conway→Dijkstra hard fork.
      throw new ProtocolException("block-fetch returned an unparsed-era block at " + point);
    }
    if (!Arrays.equals(view.headerHash(), expectedHeaderHash)) {
      throw new ProtocolException("block-fetch returned the wrong block at " + point);
    }
    // The body must match the header's committed block_body_hash, so a peer cannot substitute a
    // different body under the announced header. Conway/legacy Leios RBs commit the merkle-of-
    // segments hash; a CIP-176 non-segregated Dijkstra body commits a flat Blake2b256 of the whole
    // block_body — and is verified ACCEPT-EITHER (verbatim OR definite-rewrite), so bean follows
    // the
    // mixed magic-164 chain (bean forges definite-committed blocks, the Haskell node
    // indefinite-committed ones). BlockView.bodyHashMatches branches on the shape (tasks
    // #184/#199).
    if (!view.bodyHashMatches(view.header().bodyHash())) {
      // Instrumentation (#184): dump computed vs declared + the body structure so a live divergence
      // pins WHICH construction/segment differs instead of just reporting "mismatch".
      throw new ProtocolException(
          "block-fetch body hash mismatch at "
              + point
              + " — computed="
              + java.util.HexFormat.of().formatHex(view.computedBodyHash())
              + " declared="
              + java.util.HexFormat.of().formatHex(view.header().bodyHash())
              + "\n"
              + view.bodyHashDiagnostics());
    }
    // A5 of the de-static plan: 0 = unattributed. This overload is the test/config seam only (no
    // production caller), so no network is ever meaningfully in scope here.
    return decodedVerifiedFetchedBlock(0L, view, raw.length, strictWireEnforce);
  }

  static DecodedBlock validateFetchedBlock(byte[] raw, BlockHeader expectedHeader, Point point) {
    // A5 of the de-static plan: 0 = unattributed. Every existing caller of this overload (tests)
    // has no network in scope; the live follow path (flushBatch) uses the 4-arg overload below.
    return validateFetchedBlock(0L, raw, expectedHeader, point);
  }

  /**
   * As above, attributing the {@code bean.block.Fetched} event to {@code networkMagic} (A5 of the
   * de-static plan). The body-size ceiling is left unwired (0 ⇒ not enforced) — this overload is
   * for callers with no protocol parameters in scope; the follow path uses the {@link
   * BlockValidator} overload below.
   */
  static DecodedBlock validateFetchedBlock(
      long networkMagic, byte[] raw, BlockHeader expectedHeader, Point point) {
    return validateFetchedBlock(networkMagic, raw, expectedHeader, point, 0L);
  }

  /**
   * F-TARGETSIZE: the live-follow overload, enforcing the receive-side body-size ceiling (AR4-02)
   * from the wired protocol parameters.
   *
   * <p>The {@code --target} path used to call the 3-argument {@code FetchedBlockVerifier.verify},
   * whose {@code maxBlockBodySize} is 0 — the "unwired/tool path" value that DISABLES the check —
   * while the multi-peer path passed the live parameter. Same follow loop, same adversary, one of
   * the two with the ceiling off. The rule is upstream's Praos header rule on the declared {@code
   * block_body_size}, so it can never reject a canonical block the network already accepted; what
   * it stops is an adversarial leader announcing an oversized body to make us fetch it.
   *
   * <p>D-BSIZE: the same validator judges the declared {@code block_body_size} of every block this
   * boundary accepts ({@link BlockValidator#judgeBlockBodySize}, count-only by default).
   *
   * @param blockValidator the live validator whose parameters carry the ceiling, or null ⇒ unwired
   */
  static DecodedBlock validateFetchedBlock(
      long networkMagic,
      byte[] raw,
      BlockHeader expectedHeader,
      Point point,
      BlockValidator blockValidator) {
    FetchedBlockVerifier.VerifiedBlock verified =
        FetchedBlockVerifier.verify(
            raw, expectedHeader, point, receiveBodyCeiling(blockValidator, point.slotNo()));
    if (blockValidator != null) {
      blockValidator.judgeBlockBodySize(verified.view(), point);
    }
    return decodedVerifiedFetchedBlock(networkMagic, verified.view(), raw.length);
  }

  /**
   * The receive-side body-size ceiling this follow is validating against: the live {@code
   * maxBlockBodySize}, or 0 when no parameters are wired (⇒ the ceiling is not enforced, the same
   * posture the unwired tool paths take). Re-read on every fetched block, so a governance enactment
   * that changed it binds the next one. The fetch boundary reads the per-slot form below (X26).
   */
  static long receiveBodyCeiling(BlockValidator blockValidator) {
    return blockValidator == null ? 0L : blockValidator.maxBlockBodySize();
  }

  /**
   * X26: the receive-side ceiling for the block at {@code slot}: the {@code maxBlockBodySize} that
   * block is judged under ({@link BlockValidator#maxBlockBodySizeAt}), so the first block of an
   * epoch that raises it, at its first crossing or after a rollback across its boundary, is not
   * measured against the live tip's smaller bound. 0 when no parameters are wired.
   */
  static long receiveBodyCeiling(BlockValidator blockValidator, long slot) {
    return blockValidator == null ? 0L : blockValidator.maxBlockBodySizeAt(slot);
  }

  private static DecodedBlock validateFetchedBlock(
      long networkMagic,
      byte[] raw,
      BlockHeader expectedHeader,
      Point point,
      long maxBlockBodySize) {
    FetchedBlockVerifier.VerifiedBlock verified =
        FetchedBlockVerifier.verify(raw, expectedHeader, point, maxBlockBodySize);
    return decodedVerifiedFetchedBlock(networkMagic, verified.view(), raw.length);
  }

  private static DecodedBlock decodedVerifiedFetchedBlock(
      long networkMagic, BlockView view, int fetchedBytes) {
    return decodedVerifiedFetchedBlock(
        networkMagic, view, fetchedBytes, StrictWireValidation.enforcementConfigured());
  }

  private static DecodedBlock decodedVerifiedFetchedBlock(
      long networkMagic, BlockView view, int fetchedBytes, boolean strictWireEnforce) {
    // Decode the transaction-bearing body — a Conway block, a legacy segregated Leios ranking block
    // (first four segwit segments), or a CIP-176 non-segregated Dijkstra body (a single block_body
    // element). ConwayShapedBody dispatches on the shape so a non-segregated body no longer throws
    // IndexOutOfBounds here (task #184).
    // Fetch boundary: a Dijkstra block must have the upstream shape (ofFetched).
    ConwayBlockBody body = ConwayShapedBody.ofFetched(view, strictWireEnforce);
    // bean.block.Fetched (bytes received + integrity-checked)
    emitFetched(networkMagic, view, fetchedBytes);
    com.zw3rk.bean.node.leios.LeiosIngestProbe.fetched(view.header()); // off by default
    return new DecodedBlock(view, body);
  }

  /**
   * The HardFork era index of the chain tip — Conway before the Conway→Dijkstra fork, Dijkstra
   * after — read from the chain store's verbatim ns8 header. Drives the era arm tx diffusion tags
   * its txids/txs with, so a tx pushed to an upstream past the fork is accepted rather than
   * rejected as a Conway-era mismatch. An empty chain ⇒ Conway (the chain starts in Conway).
   *
   * <p>Package-visible so the multi-peer follow path ({@code FullNodeMain} → {@code
   * MultiPeerFollower.tcpFactory}) threads the identical live-tip era arm (LF-8, #187) — a leios
   * producer under {@code --peers} diffuses through {@code MultiPeerFollower}, not this class.
   *
   * <p>A-ERA-FORGE: the Conway default is deliberate and harmless. The tip era is empty only for an
   * empty chain or an ns8 index beyond every known era, and the follower never stores a header of
   * an era it cannot parse. The value only tags the txids/txs this node diffuses; a wrong tag makes
   * a peer refuse the tx, which is the same outcome as not diffusing it. No block is validated or
   * forged from it. Throwing here instead would end the tx-submission session.
   */
  static int currentEraIndex(ChainDb chainDb) {
    return chainDb
        .tip()
        .flatMap(b -> BlockHeader.decode(b.header()).era())
        .orElse(Era.CONWAY)
        .telescopeIndex();
  }

  /**
   * PERF-ALLOC-R3-06: era-index supplier that re-reads the tip only when it moves. The tip block's
   * era changes only across an era boundary, so caching the index by tip identity avoids a tip read
   * plus header decode on every diffused transaction. A miss re-derives via {@link
   * #currentEraIndex(ChainDb)}, so the value is identical on every call.
   */
  static IntSupplier cachedEraIndexSupplier(ChainDb chainDb) {
    record TipEra(ImmutableDb.StoredBlock tip, int eraIndex) {}
    AtomicReference<TipEra> cached = new AtomicReference<>();
    return () -> {
      ImmutableDb.StoredBlock tip = chainDb.tip().orElse(null);
      TipEra hit = cached.get();
      if (hit == null || hit.tip() != tip) {
        int eraIndex = currentEraIndex(chainDb);
        cached.set(new TipEra(tip, eraIndex));
        return eraIndex;
      }
      return hit.eraIndex();
    };
  }

  /**
   * WS64: build the one structured rejection record for {@code rejected} — a block-path {@link
   * ValidationException} (phase-1, phase-2, or L-SDH script integrity; {@code blockValidator} names
   * which) or a {@link HeaderValidationException} (CONS-1) — and hand it, with the raw block and a
   * public-data state JSON, to {@code forensics} for logging and bounded capture.
   *
   * <p>Package-private and taking its inputs directly, rather than reaching back into {@code hdr}/
   * {@code decoded} from inside {@code flushBatch}, so a test can call it without a live follow
   * loop, a network peer, or a real {@link ChainDb} — see {@code NodeFollowerBlockRejectionTest}.
   *
   * @param blockValidator the validator the rejected block was judged against, or {@code null} off
   *     a path with none wired (then every ledger rejection reports {@link
   *     BlockValidator#PHASE1_BASELINE_CAUSE} — the conservative "cause unknown" default); unused
   *     for a header rejection, which carries no ledger cause
   * @param decoded the rejected block, for item 2's raw-bytes capture — {@code null} for a header
   *     rejection (CONS-1 runs before a block is even fetched, so there is nothing decoded yet)
   */
  static void recordBlockRejection(
      RejectedBlockForensics forensics,
      BlockValidator blockValidator,
      BlockHeader hdr,
      DecodedBlock decoded,
      RuntimeException rejected) {
    RejectedBlockForensics.Rejection r = rejectionFor(blockValidator, hdr, rejected);
    byte[] rawBlock = decoded == null ? null : decoded.view().raw();
    forensics.onRejected(r, rawBlock, RejectedBlockForensics.stateJsonFor(r, rejected));
  }

  /**
   * Pure classifier behind {@link #recordBlockRejection} — the test seam ({@code
   * NodeFollowerBlockRejectionTest} asserts on the returned record directly, with no logger/dir to
   * intercept).
   */
  static RejectedBlockForensics.Rejection rejectionFor(
      BlockValidator blockValidator, BlockHeader hdr, RuntimeException rejected) {
    String cause;
    Optional<String> killSwitch;
    if (rejected instanceof HeaderValidationException) {
      cause = RejectedBlockForensics.HEADER_CAUSE;
      killSwitch = Optional.empty(); // CONS-1 has no per-rule switch — see HeaderMonitor#setEnforce
    } else {
      cause =
          blockValidator == null
              ? BlockValidator.PHASE1_BASELINE_CAUSE
              : blockValidator.lastRejectionCause().orElse(BlockValidator.PHASE1_BASELINE_CAUSE);
      killSwitch = BlockValidator.killSwitchPropertyFor(cause);
    }
    String era = hdr.era().map(Enum::name).orElse("UNKNOWN");
    return new RejectedBlockForensics.Rejection(
        cause, killSwitch, hdr.headerHash(), hdr.slot(), era, rejected.getMessage());
  }

  /**
   * Dump a block we could not decode to {@code <dir>/bad-block-<slot>.hex} for offline diagnosis.
   * {@code dir} honours {@code --db-dir} (CLEAN-3) rather than always being cwd-relative; it is
   * created if missing. Package-private for {@code NodeFollowerDumpBadBlockTest}.
   */
  static void dumpBadBlock(Path dir, Point point, byte[] raw) {
    if (raw == null) {
      return;
    }
    Path out = dir.resolve("bad-block-" + point.slotNo() + ".hex");
    try {
      Files.createDirectories(dir);
      Files.writeString(out, java.util.HexFormat.of().formatHex(raw));
      LOG.log(
          System.Logger.Level.WARNING,
          "  wrote " + raw.length + " bytes to " + out + " for diagnosis");
    } catch (IOException e) {
      // diagnostics only — never let a dump failure mask the original error, but don't swallow it
      // silently either (CLEAN-3): a missing cwd db/ used to make the dump vanish without a trace.
      LOG.log(System.Logger.Level.WARNING, "failed to write bad-block dump to " + out, e);
    }
  }

  /**
   * Persist a followed block into the chain store, then apply it to the ledger sinks — in
   * <b>that</b> order. The store add comes first deliberately: {@code addBlock} reports whether the
   * block links onto our chain at all, and applying a non-linking block would fold a fork we are
   * not on into the live state. A failed apply is compensated by rewinding both the store and the
   * sinks to the parent (see {@code rollbackLedgerToParent}), so the two never diverge;
   * re-application is idempotent per point, so a retry of an already-applied block is a no-op.
   *
   * <p><b>Consequence for anything reading derived state.</b> Between the add and the apply the
   * chain tip is this block while the UTxO, reward-account and mempool state still describe its
   * parent. That window is real and load-bearing: the block forge must not build on a tip whose
   * effects the mempool has not seen, or it signs a body that is invalid on the very tip it
   * extends. The forge is gated on {@code Mempool#revalidatedAtMatches} for exactly this reason
   * (#204) — do not assume a fresh {@code chainDb.tip()} implies fresh derived state.
   *
   * <p>Visible for testing the consistency invariant.
   */
  static boolean persistFollowedBlock(
      ChainDb chainDb, BlockSink ledger, LedgerPoint point, ChainDb.Block block, byte[] raw) {
    return persistFollowedBlock(chainDb, ledger, point, block, raw, StageTimer.NOOP);
  }

  /**
   * As {@link #persistFollowedBlock(ChainDb, BlockSink, LedgerPoint, ChainDb.Block, byte[])}, but
   * attributing the chain-store add to {@link StageTimer.Stage#PERSIST} and the ledger apply to
   * {@link StageTimer.Stage#APPLY} (the replay benchmark passes a recorder; production passes
   * {@link StageTimer#NOOP}).
   *
   * @return true only when {@code addBlock} newly linked this block onto our chain. An already-held
   *     block is still applied and returns false. A block that is not on our chain returns false
   *     without applying.
   */
  static boolean persistFollowedBlock(
      ChainDb chainDb,
      BlockSink ledger,
      LedgerPoint point,
      ChainDb.Block block,
      byte[] raw,
      StageTimer timer) {
    // Add to the chain store FIRST: addBlock returns false (changing nothing) when the block does
    // not link to our current tip, so a non-linking block — which a buggy or hostile peer can send
    // as a RollForward — never reaches the ledger (N2N-10b). The chain store and the UTxO must
    // advance together or not at all. The explicit <Boolean> witness binds the Supplier overload
    // (so we get addBlock's result), not the void Runnable one.
    boolean linked = timer.<Boolean>time(StageTimer.Stage.PERSIST, () -> chainDb.addBlock(block));
    // addBlock returns false in TWO cases: a non-linking block (a hostile/buggy RollForward that
    // does
    // not extend our chain — must never reach the ledger, N2N-10b) AND a block our chain store
    // already holds. The latter is the normal fresh-Mithril-snapshot path: the ledger/UTxO snapshot
    // lags the immutable tip, so catching up re-follows blocks the store already has — and those
    // MUST
    // still be applied to advance the UTxO overlay to the immutable tip. Otherwise every spend of
    // an
    // output created in that gap fails "input not found" / "no Plutus script found (tag=SPEND)" — a
    // self-inflicted phase-1/phase-2 divergence on every tx touching a gap UTxO. applyBlock is
    // idempotent (it skips blocks at/before the overlay point), so a re-fetch never double-applies.
    // Distinguish the two false cases by whether the block is in our chain.
    boolean inOurChain = linked || chainDb.get(block.hash()).isPresent();
    if (!inOurChain) {
      return false; // does not extend our chain — do not touch the ledger
    }
    if (ledger != null) {
      try {
        timer.time(
            StageTimer.Stage.APPLY,
            () -> {
              ledger.applyBlock(point, raw);
            });
      } catch (RuntimeException applyFailed) {
        // A freshly-linked block that linked + stored but failed to apply (e.g. a
        // transiently-truncated block-fetch): roll the chain store back to the parent so the stored
        // tip never leads the ledger; it is then re-fetched and re-applied on reconnect (applyBlock
        // is idempotent per point). An already-held block we are merely re-applying was not added
        // here, so there is nothing to roll back.
        if (linked) {
          chainDb.rollbackTo(block.prevHash());
        }
        // A1/STATE-01: the chain store and the ledger sink(s) must move together or not at all. A
        // CompositeBlockSink can commit this block in an earlier sink before a later one throws
        // (partial fan-out), or a single sink can mutate before throwing — so also rewind the
        // ledger
        // to the parent. Idempotent: a sink already at/behind the parent is unchanged.
        rollbackLedgerToParent(chainDb, ledger, block);
        throw applyFailed;
      }
    }
    return linked;
  }

  /** One {@code AddedToCurrentChain} after a forward block was newly linked. */
  static void traceForwardAdopt(BlockHeader header) {
    LocliTraceHookup.emit(
        () ->
            TraceEvents.addedToCurrentChain(
                LocliTraceHookup.hex(header.headerHash()) + "@" + header.slot()));
  }

  /**
   * Rewind the ledger sink to this block's parent after a failed apply, so it never leads the chain
   * store (A1/STATE-01). The parent point is {@code (prevSlot, prevHash)}, resolved by hash from
   * the chain store (after a {@code linked} rollback the parent is the tip; for the re-apply of an
   * already-held block the chain store is untouched but still holds the parent). A parent that is
   * origin / not stored ⇒ nothing to roll back to (matching the "rollback below the stored chain is
   * declined" chain-store rule). A rollback only ever moves a sink <em>backward</em>: if the sink
   * reports a point already behind the parent, leave it to re-apply forward rather than
   * forward-jump it.
   */
  private static void rollbackLedgerToParent(
      ChainDb chainDb, BlockSink ledger, ChainDb.Block block) {
    if (ledger == null) {
      return;
    }
    Optional<ImmutableDb.StoredBlock> parent = chainDb.get(block.prevHash());
    if (parent.isEmpty()) {
      return;
    }
    ImmutableDb.StoredBlock p = parent.get();
    Optional<LedgerPoint> at = ledger.appliedPoint();
    if (at.isPresent() && at.get().slot() < p.slotNo()) {
      return; // the sink is still behind the parent — a rollback here would be a forward jump
    }
    ledger.rollbackTo(new LedgerPoint(p.slotNo(), p.hash()));
  }

  /**
   * The resume point using the overlay's <b>live</b> applied point ({@link BlockSink#appliedPoint},
   * advancing per block), falling back to {@code coldStart} (the startup snapshot point) only when
   * no sink has applied anything yet. Delegates to {@link #resumeStart(Point, Point)}, so the
   * no-gap invariant is preserved — but using the live point means a mid-catch-up reconnect resumes
   * <em>forward</em> from where the overlay is, instead of rewinding to the snapshot (which looped
   * forever against a relay that dropped the connection every ~261 blocks). Pure / unit-testable.
   */
  public static Point resumeStart(
      Point chainDbTip, Optional<LedgerPoint> overlayApplied, Point coldStart) {
    Point overlay = overlayApplied.map(lp -> Point.at(lp.slot(), lp.hash())).orElse(coldStart);
    return resumeStart(chainDbTip, overlay);
  }

  public static Point resumeStart(Point chainDbTip, Point overlayPoint) {
    if (chainDbTip == null) {
      // Cold store: catch up from the overlay's point (the snapshot base), or origin if no overlay.
      return overlayPoint != null ? overlayPoint : Point.ORIGIN;
    }
    if (overlayPoint == null || overlayPoint.isOrigin()) {
      return chainDbTip; // no overlay to stay behind — resume from the stored tip.
    }
    // Start no later than the overlay: the earlier slot wins, so a behind overlay catches up.
    return overlayPoint.slotNo() < chainDbTip.slotNo() ? overlayPoint : chainDbTip;
  }

  /**
   * Whether the #74 cross-restart overlay heal (rewind the overlay's applied point back to the
   * durable chain-store tip, so the re-followed window is genuinely re-applied) should run for this
   * connection.
   *
   * <p>It runs only when (a) this is the <b>first</b> connection of the process — the heal
   * reconciles an inconsistency two prior runs left behind (the overlay checkpoint of an earlier
   * run persisted past blocks this run's chain store lost), so it is a start-of-process concern —
   * and (b) the overlay's applied point is genuinely <b>ahead</b> of the chain-store tip (a real,
   * non-origin gap). On an in-process reconnect the overlay's live {@code currentPoint} advanced
   * monotonically as blocks were applied and is the authority for the resume; re-running the heal
   * then rewound the correctly-advanced overlay backward whenever the chain-store tip transiently
   * dipped below it mid-rebuild (e.g. a relay rollback the overlay's post-flush window declined),
   * making a from-genesis overlay rebuild "resume from slot 0" on every relay drop and never
   * complete (magic-164, 2026-06-25). Pure / unit-testable.
   *
   * @param firstConnection whether this is the process's first connection (vs a reconnect)
   * @param chainDbTip the durable chain-store tip, or {@code null} when the store is empty
   * @param overlayPoint the overlay's live applied point, or {@code null}/origin when none
   */
  public static boolean shouldRealignOverlay(
      boolean firstConnection, Point chainDbTip, Point overlayPoint) {
    return firstConnection
        && chainDbTip != null
        && overlayPoint != null
        && !overlayPoint.isOrigin()
        && overlayPoint.slotNo() > chainDbTip.slotNo();
  }

  /**
   * Where the follow re-anchors a connection. On the process's <b>first</b> connection this is the
   * no-gap startup resume ({@link #resumeStart}): the earlier of the chain-store tip and the
   * overlay's applied point, so the follow never starts ahead of the overlay and a behind overlay
   * is caught up from its own point. On an in-process <b>reconnect</b> the overlay's <em>live</em>
   * applied point is the sole authority — resume from it directly, <b>never</b> min'd back down by
   * a chain-store tip that may have transiently dipped below it (a relay rollback, or the durable
   * tip lagging the live in-memory overlay). Min'ing it down rewound the rebuild below where the
   * overlay actually was on every relay drop, so a from-genesis overlay rebuild looped "resuming
   * from slot 0/479" forever and never reached the tip (magic-164, 2026-06-25). The overlay's apply
   * is idempotent (a block at or below {@code currentPoint} is skipped), so re-sent blocks are
   * harmless. Falls back to the startup resume when the overlay has applied nothing yet (a cold
   * reconnect with an empty sink). Pure / unit-testable.
   *
   * @param firstConnection whether this is the process's first connection (vs a reconnect)
   * @param chainDbTip the durable chain-store tip, or {@code null} when the store is empty
   * @param overlayApplied the overlay's live applied point, or empty when nothing applied yet
   * @param coldStart the startup snapshot/genesis point (the cold-start fallback)
   */
  public static Point resumeFor(
      boolean firstConnection,
      Point chainDbTip,
      Optional<LedgerPoint> overlayApplied,
      Point coldStart) {
    if (firstConnection || overlayApplied.isEmpty()) {
      return resumeStart(chainDbTip, overlayApplied, coldStart);
    }
    LedgerPoint live = overlayApplied.get();
    return Point.at(live.slot(), live.hash()); // reconnect: the live overlay point, forward only
  }

  /**
   * Roll the chain DB back to a RollBackward point — the rollback→storage wiring the one-shot
   * follower lacked (H-6). A rollback to origin (a reorg below the whole stored chain) is beyond a
   * normal follow and is declined.
   */
  public static boolean rollBackTo(ChainDb chainDb, Point point) {
    if (point.isOrigin()) {
      return false;
    }
    Optional<ChainExtension.Parent> target = chainDb.extensionParent(point.hash());
    if (target.isEmpty()
        || (target.get().positioned() && target.get().slotNo() != point.slotNo())) {
      return false;
    }
    return chainDb.rollbackTo(point.hash());
  }

  /**
   * Whether a mid-connection {@code RollBackward} the chain store declined must end the connection
   * (resync) instead of being absorbed (ZD63). Every declined rollback does, including one to
   * ORIGIN: the store never rolls below its whole chain, so absorbing it left the follow on
   * origin-era blocks that cannot extend the tip until the stall watchdog fired. The one exception
   * is an empty store, where a rollback to ORIGIN is already satisfied.
   */
  static boolean rollbackRefused(boolean rolled, Point point, boolean chainStoreEmpty) {
    return !rolled && !(point.isOrigin() && chainStoreEmpty);
  }

  /**
   * CON24-1: the {@code RollBackward} branch's pre-mutation guard. Throws {@link ProtocolException}
   * when the {@link HeaderMonitor} cannot rewind to {@code point} — so the follow fails closed
   * before {@link #rollBackTo} or the ledger sink is mutated. A no-op when no monitor is wired (the
   * follow's monitors are optional) or for a rollback to ORIGIN. Package-private for the
   * regression.
   */
  static void guardHeaderStateRewindable(HeaderMonitor headerMonitor, Point point) {
    if (!point.isOrigin()
        && headerMonitor != null
        && !headerMonitor.canRollbackTo(new LedgerPoint(point.slotNo(), point.hash()))) {
      throw new ProtocolException(
          "peer rolled back to "
              + point
              + " but the header monitor's state at that point is no longer retained — resyncing"
              + " rather than folding the replacement branch onto stale η (A-HIGH-05)");
    }
  }

  /**
   * A-HIGH-05: rewind the {@link HeaderMonitor}'s live η/opcert state to a {@code RollBackward}
   * point, consistently with the ChainDb and the ledger sink. A no-op when no monitor is wired (the
   * follow's monitors are optional) or for a rollback to ORIGIN (declined by {@link #rollBackTo}
   * before this runs).
   *
   * <p><b>Fail-closed.</b> When the monitor cannot rewind exactly — the point's state has fallen
   * out of its bounded per-header history, which honest Praos never requires — this throws, exactly
   * as a ChainDb-refused rollback does: continuing would fold the replacement branch onto nonces
   * that still carry the rolled-off blocks and hand the producer a wrong η for the rest of the
   * process. Package-private for the regression.
   */
  static void rewindHeaderStateOnRollback(HeaderMonitor headerMonitor, Point point) {
    if (headerMonitor == null || point.isOrigin()) {
      return;
    }
    if (!headerMonitor.rollbackTo(new LedgerPoint(point.slotNo(), point.hash()))) {
      throw new ProtocolException(
          "peer rolled back to "
              + point
              + " but the header monitor's state at that point is no longer retained — resyncing"
              + " rather than folding the replacement branch onto stale η (A-HIGH-05)");
    }
  }

  /** The single-peer follow, as {@link StrayInterrupt} counts it (it runs on {@code main}). */
  static final String SINGLE_PEER_FOLLOW_NAME = "single-peer follow";

  /**
   * The reconnect back-off: wait {@code millis} unless the node stops. Nothing in bean interrupts
   * the follow to stop it (it stops through {@code running}). This used to set the interrupt status
   * again and return, so every later back-off returned at once and every interruptible connect on
   * the thread failed: the follow redialled back to back (2026-11-21 postmortem, "Exposure"). A
   * stray interrupt is absorbed now (cleared, counted, logged) and the rest of the back-off is
   * still waited; when {@code running} is false the wait ends at once.
   */
  static void reconnectBackoff(long millis, BooleanSupplier running) {
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(millis);
    while (true) {
      long leftNanos = deadline - System.nanoTime();
      if (leftNanos <= 0) {
        return;
      }
      try {
        java.util.concurrent.TimeUnit.NANOSECONDS.sleep(leftNanos);
        return;
      } catch (InterruptedException e) {
        if (!StrayInterrupt.absorb(SINGLE_PEER_FOLLOW_NAME, running.getAsBoolean())) {
          return; // stopping: the status stays set and the follow loop exits on `running`
        }
      }
    }
  }

  /**
   * Probe keep-alive every {@link #KEEP_ALIVE_INTERVAL_MILLIS} so the peer's liveness timer never
   * expires during a long catch-up (which the relay answers with a connection reset — observed as a
   * ~97 s constant drop even while ChainSync/BlockFetch were busy). Runs on its own virtual thread
   * for the lifetime of one connection: it returns when {@code running} goes false (graceful stop)
   * or when {@code probe} throws because the channel closed on a disconnect — the follow loop then
   * reconnects. The cookie rotates so each probe expects its own echo.
   */
  private static void periodicKeepAlive(
      KeepAliveClient keepAlive,
      BooleanSupplier running,
      RttTracker rttTracker,
      String peerId,
      Runnable closeOnFailure) {
    int[] cookie = {KEEP_ALIVE_COOKIE};
    KeepAliveRunner.runPeriodic(
        KEEP_ALIVE_INTERVAL_MILLIS,
        running,
        () -> {
          cookie[0] = KeepAlive.nextCookie(cookie[0]); // HC14: random, never the last
          // Probe + measure the RTT into the shared tracker, then log it. This upstream is OUTBOUND
          // (we dialed it), though the dial may traverse the operator's reverse SSH forward (#49).
          KeepAliveRtt.probeAndRecord(keepAlive, rttTracker, peerId, cookie[0]);
          LOG.log(
              System.Logger.Level.INFO,
              KeepAliveRtt.logLine(KeepAliveRtt.Direction.OUTBOUND, peerId, rttTracker));
        },
        closeOnFailure);
  }

  /**
   * #124: the producer-grade single-peer follow stall watchdog loop, run on a side virtual thread
   * per connection (the follow thread itself blocks in {@code chainSync.receiveNext()}). Samples
   * {@code tipVersion} every {@code sampleMillis}; if the tip stays frozen past {@code stallMillis}
   * while {@code connectionAlive} holds, it invokes {@code forceClose} exactly once — force-closing
   * the bearer, which throws in the blocked {@code receiveNext()} so the follow's {@code catch}
   * reconnects and re-anchors via {@code findIntersect}. It then returns; the reconnect starts a
   * fresh watchdog. Ends (without firing) when the connection drops or shutdown flips {@code
   * connectionAlive} false, or on interrupt.
   *
   * <p>Uses the pure {@link FollowStallWatchdog} state machine (shared with the multi-peer path): a
   * tip change resets the window, so this only fires on a genuine freeze — never during a catch-up
   * where the tip is advancing. FOLLOW-8: {@code peerAhead} is the {@code hasPeers} gate — the
   * watchdog fires only when the frozen tip is ALSO strictly behind the peer's advertised tip (a
   * real fetch-stall), never on an ordinary quiet inter-block gap where we are level with the peer
   * and a reconnect would get nothing new. Package-private for the wiring test.
   */
  static void runFollowStallWatchdog(
      LongSupplier tipVersion,
      BooleanSupplier connectionAlive,
      BooleanSupplier peerAhead,
      long stallMillis,
      long sampleMillis,
      Runnable forceClose) {
    FollowStallWatchdog watchdog =
        new FollowStallWatchdog(stallMillis, tipVersion.getAsLong(), System.currentTimeMillis());
    while (connectionAlive.getAsBoolean()) {
      try {
        Thread.sleep(sampleMillis);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return; // connection ended / shutdown — stop watching
      }
      // Re-check after the sleep: the connection may have dropped while we were parked, in which
      // case the follow is already reconnecting and we must NOT close its (possibly fresh) mux.
      if (!connectionAlive.getAsBoolean()) {
        return;
      }
      // FOLLOW-8: sample peer-ahead FRESH each tick — a tip that is frozen but level with the peer
      // is a normal quiet gap (peerAhead false ⇒ no fire); only a frozen tip a peer has moved past
      // is the keepalive-masked fetch-stall this watchdog exists to break.
      if (watchdog.stalled(
          tipVersion.getAsLong(), peerAhead.getAsBoolean(), System.currentTimeMillis())) {
        forceClose.run(); // break the blocked receiveNext → follow catch → reconnect + re-anchor
        return; // one force-close per connection; the reconnect starts a fresh watchdog
      }
    }
  }
}
