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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.network.protocols.handshake.PeerConnectionException;
import com.zw3rk.bean.network.protocols.handshake.PeerConnector;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.node.n2n.PeerDiscovery;
import com.zw3rk.bean.node.n2n.PeerEndpoint;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.ToIntFunction;

/**
 * Trustless from-genesis sync over N2N (M8-net) with <b>parallel multi-connection BlockFetch</b>. A
 * single ChainSync connection streams the chain's headers in order (the canonical sequence of
 * points); those points are batched into fixed-size <b>units</b> and fetched concurrently across N
 * BlockFetch connections (to one or several peers). Since single-peer BlockFetch is
 * request/response (one range in flight, RTT-bound), N connections give ~N× the download — the
 * chain is linear so blocks must be <em>applied</em> in order, but they can be <em>fetched</em> out
 * of order and reordered before the store.
 *
 * <pre>
 *   header  (1 conn) ── ordered points ──▶ unitQueue ──▶ fetch workers (N conns, parallel)
 *                                                              │ (seq, blocks)
 *                                                              ▼
 *                                              reorder buffer ──▶ store (apply in seq order)
 * </pre>
 *
 * Backpressure: a permit semaphore bounds the units in flight (memory). KeepAlive probes keep every
 * connection live. Consensus (header) enforcement is layered separately (the staking-ledger long
 * pole); this is the ledger + structural-continuity sync that produces the download + validated
 * store.
 */
public final class FromGenesisSync {

  private static final System.Logger LOG = System.getLogger(FromGenesisSync.class.getName());

  /** A peer to connect to. */
  public record Peer(String host, int port) {}

  private static PeerEndpoint endpoint(Peer peer) {
    return new PeerEndpoint(peer.host(), peer.port());
  }

  private static Peer peer(PeerEndpoint endpoint) {
    return new Peer(endpoint.host(), endpoint.port());
  }

  /** A unit of work: a contiguous run of points (a BlockFetch range), with its chain-order seq. */
  private record Unit(long seq, List<Point> points) {}

  /**
   * The largest block a unit may hold, for the heap bound of {@link #inFlightUnits}: the Conway
   * {@code maxBlockBodySize} of mainnet (90112) plus the header. Earlier eras' blocks are smaller.
   */
  static final long MAX_BLOCK_BYTES = 90_112 + 1_100;

  /**
   * How many units may be produced and not yet stored: {@code 3 × fetchConnections + 2}, capped so
   * that that many units of full blocks take at most half of {@code maxHeapBytes} (at least 2). The
   * other half is for the store's decode batch and the certified chunk being assembled.
   *
   * <p>Release item 2 (mainnet from genesis, 2026-11-21): uncapped, 64 connections allowed 194
   * units of 1000 blocks, about 17 GB of full Conway blocks; the run ended with {@code
   * OutOfMemoryError: Java heap space} at {@code -Xmx8g} in epoch 315.
   */
  static int inFlightUnits(int fetchConnections, int unitSize, long maxHeapBytes) {
    long byConnections = 3L * fetchConnections + 2;
    long byHeap = (maxHeapBytes / 2) / Math.max(1L, (long) unitSize * MAX_BLOCK_BYTES);
    return (int) Math.max(2, Math.min(byConnections, byHeap));
  }

  private static final int CHAINSYNC_PIPELINE = 500; // peer resets above ~1000; 500 is safe
  private static final long KEEP_ALIVE_INTERVAL_MILLIS = 20_000;
  // Max units (each `unitSize` blocks) the store drains into one MultiEraReplay batch — a big batch
  // saturates all cores on the parallel decode+verify, bounded so the transient decoded-block heap
  // stays reasonable (e.g. 16 × 1000 × ~40 KB ≈ 640 MB at the Shelley+ block size). (M8-net #29.)
  private static final int STORE_DRAIN_UNITS = 16;
  // Fix B (head-of-line hedge): when this many later units have piled in the reorder buffer behind
  // a not-yet-ready nextSeq, that unit's worker is a straggler — re-fetch it on a second peer.
  private static final int HEDGE_REORDER_THRESHOLD = 24;
  // Header-pace fix (M8-net #31): the single header connection's PEER paces the whole sync (a slow
  // header peer measured 21 MB/s, a fast one 38). Re-evaluate the header peer every this-many units
  // and migrate to a KNOWN peer only when it is decisively (≥ this-ratio×) faster — so the header
  // is
  // not hostage to a random slow peer, without churny reconnects to a marginally-faster one.
  private static final long HEADER_UPGRADE_INTERVAL_UNITS = 50;
  private static final double HEADER_UPGRADE_RATIO = 1.5;
  // Turbo coverage (#19): the SINGLE header stream paces how much of a pass's requested span it
  // enumerates — it stops as soon as its connected peer reaches THAT peer's served tip (a
  // collectUnit that returns fewer points than asked, driven by MsgAwaitReply). When that tip is
  // still below the requested maxBlocks (a lagging / anycast-stale / partial header source, NOT the
  // real chain tip) the stream MIGRATES to another pool peer and continues from its last point,
  // rather than ending the pass short. The true network tip is concluded — and the stream stops —
  // only after this many CONSECUTIVE empty rounds (no reachable peer serves anything past the last
  // point). Generous enough to sample past a few stale peers / anycast machines for a turbo residue
  // pass (maxBlocks = quorumTip − k); for a to-tip from-genesis run (maxBlocks = Long.MAX_VALUE) it
  // is just a handful of extra probes at the very end, once, before the follower takes over.
  private static final int MAX_HEADER_TIP_CONFIRMATIONS = 8;
  // Max connect attempts a single openBestPeer pass makes before backing off. Bounds one
  // reconnect's
  // cost now that the ledger-peer harvest can grow the candidate pool to thousands (many stale/dead
  // pool relays): a worker tries the selector's picks (audition unknowns, then exploit the proven)
  // up to this many times — enough to hit a live peer in a healthy pool — then yields (500ms) so
  // the
  // failures it recorded steer the next pass, instead of grinding through a whole dead tail in one
  // pass. The other workers keep fetching meanwhile (connections are sticky).
  private static final int MAX_OPEN_ATTEMPTS_PER_PASS = 24;

  /**
   * A-HIGH-06: wall-clock deadline for ONE unit's BlockFetch range, and for one header {@code
   * collectUnit} round. Every mini-protocol receive is untimed ({@code MuxChannel} parks in {@code
   * awaitUninterruptibly}) and this sync runs its own 20 s KeepAlive prober on each bearer, so
   * bytes keep flowing and the mux's own {@code DEFAULT_READ_TIMEOUT_MILLIS} (135 s) never fires: a
   * peer that answers KeepAlive but stops serving BlockFetch/ChainSync used to hold its fetch slot
   * (or the single header stream) <b>forever</b>, wedging the whole sync. The deadline is
   * deliberately just under the mux read timeout — a peer serving anything at all beats it
   * comfortably, while a keepalive-masked stall forfeits the slot and the unit is re-queued for
   * another peer. Overridable per-process via {@code -Dcardano.bean.sync.fetch.deadline.millis} /
   * {@code -Dcardano.bean.sync.header.deadline.millis}.
   */
  static final long DEFAULT_STAGE_DEADLINE_MILLIS = 120_000L;

  private static long fetchDeadlineMillis() {
    return Long.getLong("cardano.bean.sync.fetch.deadline.millis", DEFAULT_STAGE_DEADLINE_MILLIS);
  }

  private static long headerDeadlineMillis() {
    return Long.getLong("cardano.bean.sync.header.deadline.millis", DEFAULT_STAGE_DEADLINE_MILLIS);
  }

  private final AdaptivePeerPool<Peer> pool;
  // Default off: -Dcardano.bean.sync.unitTimers=<file> times every unit fetch and every store wait.
  private final SyncUnitTimers timers = SyncUnitTimers.fromProperty();
  // The overdue hedge of the head unit (OFF by default, owner 2026-11-24; see OverdueHedge for the properties).
  private final OverdueHedge overdueHedge = OverdueHedge.fromProperties();
  private final long networkMagic;
  private final long byronSlotsPerEpoch;
  private final EpochSchedule epochSchedule;
  private final SyncStore store;
  private final int unitSize;
  private final int fetchConnections;

  // Latency scorecard sink — connect() reports each peer's TCP connect RTT here. Set at run() start
  // to the run's PeerScoreboard::recordLatency (a run-local board); volatile so the fetch worker
  // threads spawned afterwards observe it. No-op until run() wires it, so connect() stays usable
  // (e.g. probing) without a board.
  private volatile java.util.function.ObjLongConsumer<Peer> connectLatencySink = (p, ns) -> {};

  // Settled catch-up stage (review R5): an external stop request, polled by the store stage once a
  // second, and a deadline on the header intersection (findIntersect and the first requestNext
  // have no deadline of their own). Defaults keep every other caller exactly as before.
  private volatile java.util.function.BooleanSupplier stopRequested = () -> false;
  private volatile long openDeadlineMillis = 0L;
  private volatile ExecutorService openDeadlinePool;

  /**
   * Bound the run from outside: {@code stopRequested} ends it at the next once-a-second poll of the
   * store stage, and {@code openDeadlineMillis} (0: none) bounds every header intersection. Returns
   * this.
   */
  public FromGenesisSync withControl(
      java.util.function.BooleanSupplier stopRequested, long openDeadlineMillis) {
    this.stopRequested = stopRequested;
    this.openDeadlineMillis = openDeadlineMillis;
    return this;
  }

  // Closed pool: the fetch set is exactly the peers given to the constructor. The curator still
  // drops a slow tail, but it never asks PeerSharing for newcomers and the ledger-relay harvest is
  // ignored, so the engine opens no connection the caller did not name. The default (open) is the
  // from-genesis behaviour and stays as it was.
  private volatile boolean closedPool = false;
  private volatile long curateIntervalMillis = POOL_CURATE_INTERVAL_MILLIS;
  private volatile Function<List<PeerEndpoint>, List<PeerEndpoint>> poolRefill;

  /**
   * Keep the fetch set to the peers given at construction: no PeerSharing refill, no harvested
   * ledger relays. The settled catch-up stage always sets this, because a block producer must open
   * only the connections its operator configured ({@code --peers}). Returns this.
   */
  public FromGenesisSync withClosedPool() {
    this.closedPool = true;
    return this;
  }

  /** Test seam: the curator's period and the PeerSharing refill it calls. */
  FromGenesisSync withPoolRefill(
      long curateIntervalMillis, Function<List<PeerEndpoint>, List<PeerEndpoint>> refill) {
    this.curateIntervalMillis = curateIntervalMillis;
    this.poolRefill = refill;
    return this;
  }

  /** The number of peers currently candidates for the fetch workers and the header stream. */
  int poolSize() {
    return pool.size();
  }

  public FromGenesisSync(
      List<Peer> peers,
      long networkMagic,
      long byronSlotsPerEpoch,
      SyncStore store,
      int unitSize,
      int fetchConnections) {
    if (peers.isEmpty()) {
      throw new IllegalArgumentException("need at least one peer");
    }
    this.pool = new AdaptivePeerPool<>(peers);
    this.networkMagic = networkMagic;
    this.poolRefill =
        seeds ->
            PeerDiscovery.discoverTransitive(seeds, networkMagic, 1, POOL_REFILL_TARGET, 5_000);
    this.byronSlotsPerEpoch = byronSlotsPerEpoch;
    this.epochSchedule = EpochSchedule.forMagic(networkMagic);
    this.store = store;
    this.unitSize = unitSize;
    this.fetchConnections = fetchConnections;
    // Ledger-peer source (ADR-0020 follow-up): as the fold validates blocks it surfaces each
    // pool-registration's relays; add the dialable ones to the fetch pool. So the trustless sync
    // discovers the chain's OWN registered relays — a complete, geographically honest set incl.
    // Asia
    // — on top of PeerSharing from the (EU/US) backbone seeds. The selector auditions the newcomers
    // and the throughput scoreboard keeps the fast ones; pool.add dedups (only new relays count).
    java.util.concurrent.atomic.AtomicInteger ledgerPeers =
        new java.util.concurrent.atomic.AtomicInteger();
    store.onPoolRelays(
        relays -> {
          if (closedPool) {
            return;
          }
          int added = pool.add(LedgerPeerHarvest.dialable(relays));
          if (added > 0) {
            int total = ledgerPeers.addAndGet(added);
            // log the first harvested peer, then every ~100, so it is visible the source is
            // live
            if (total - added == 0 || total / 100 > (total - added) / 100) {
              LOG.log(
                  System.Logger.Level.INFO,
                  String.format(
                      "[from-genesis] ledger peers: %d on-chain pool relays added to the fetch"
                          + " pool",
                      total));
            }
          }
        });
  }

  /** What one sync run accomplished. */
  public record Result(long blocksStored, long chainLinkViolations, long witnessViolations) {}

  public Result run(long maxBlocks) {
    // A-HIGH-06: every LIVE bearer, so the finally below closes them all. Previously only the FIRST
    // header mux was tracked: every worker connection (and every header reconnect/migration)
    // escaped
    // the registry, so on an abnormal exit their sockets stayed open and a worker abandoned inside
    // an
    // untimed receive was never unblocked — shutdown could hang on the join. Concurrent (the
    // vthread
    // workers register/deregister their own) and self-pruning, so a multi-hour sync's reconnects
    // cannot accumulate dead muxes.
    Set<Mux> muxes = ConcurrentHashMap.newKeySet();
    // A-HIGH-06: the stage-deadline executor (see withDeadline). Virtual threads: an abandoned read
    // costs one parked vthread until its bearer is closed, which the caller's error path does at
    // once.
    ExecutorService deadlinePool =
        Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("sync-deadline-", 0).factory());
    this.openDeadlinePool = deadlinePool;
    List<Thread> threads = new java.util.concurrent.CopyOnWriteArrayList<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicBoolean stop = new AtomicBoolean(false);
    // Reorder buffer + completion coordination, all guarded by `lock`.
    Object lock = new Object();
    Map<Long, List<byte[]>> ready = new HashMap<>();
    // Fix B: in-flight unit by seq (so the store can re-fetch a stuck head-of-line unit) + the seqs
    // already hedged (so each straggler is re-issued at most once). Both guarded by `lock`.
    Map<Long, Unit> assigned = new HashMap<>();
    Set<Long> hedged = new HashSet<>();
    // Overdue hedge: copies issued per head unit (guarded by `lock`).
    Map<Long, Integer> overdueCopies = new HashMap<>();
    // Watermark: the next seq the store will apply. A deposit (or poll) of a seq < this is a stale
    // hedge duplicate (the unit was already stored) and is dropped — so a hedge race can never
    // re-add an orphan to the reorder buffer. Guarded by `lock`.
    long[] storedSeq = {0};
    long[] totalUnits = {-1}; // set by the header stage when it knows the final unit count
    BlockingQueue<Unit> unitQueue = new ArrayBlockingQueue<>(2 * fetchConnections + 2);
    // Bounds produced-but-unconsumed units, and with them the fetched blocks the heap holds.
    final int inFlightCap =
        inFlightUnits(fetchConnections, unitSize, Runtime.getRuntime().maxMemory());
    Semaphore inFlight = new Semaphore(inFlightCap);
    try {
      // Header connection — a pool peer that accepts our intersection. On a RESUME we intersect at
      // the stored tip (only new blocks stream); on a fresh store, at origin (re-streaming origin
      // onto a non-empty store would re-fetch everything — M8-net #28). The header is a single
      // ChainSync stream, but it RECONNECTS to another pool peer — re-intersecting at the LAST
      // point
      // it produced — whenever the connection drops, so a public relay reset mid-sync no longer
      // aborts a multi-hour run (M8-net #29; previously the sync died on "mux channel 2 closed").
      AtomicInteger headerCursor = new AtomicInteger(0);
      List<Point> startIntersect = resumeIntersect(store.resumePoint());
      // Peer scoreboard (turbo-p2p #1): created BEFORE the header so the header stage can grade and
      // migrate its peer too (header-pace fix, M8-net #31) and the fetch workers share the same
      // one.
      PeerScoreboard<Peer> scoreboard = PeerScoreboard.withDefaultAlpha();
      // Feed every TCP connect's RTT into the scoreboard's latency scorecard, so an un-fetched peer
      // is auditioned by proximity (a low-RTT, typically closer relay before a distant one) —
      // useful
      // now that the ledger-peer harvest adds the whole world's pool relays to the pool.
      this.connectLatencySink = scoreboard::recordLatency;
      // Cold start: known-fast peer first, else first-connectable that accepts the intersect (fast
      // startup — at t0 the scoreboard is empty so this still cycles the pool). NOTE: an earlier
      // "probe-N-and-pick-lowest-RTT" header variant hung startup for minutes — findIntersect has
      // no
      // per-probe timeout, so a peer that connects then stalls blocks the whole probe. Once fetch
      // grades peers, the header MIGRATES to a fast one (the single header peer paces the sync —
      // M8-net #31, the 21-vs-38 MB/s gap).
      HeaderConn hc0 =
          openHeader(
              startIntersect,
              headerCursor,
              scoreboard,
              stopOrRequested(stop, stopRequested),
              Integer.MAX_VALUE);
      if (hc0 == null) {
        throw new ProtocolException(
            "no peer accepted the resume/origin intersection " + startIntersect);
      }
      muxes.add(hc0.mux());
      threads.add(keepAlive(hc0.mux(), stop));

      final HeaderConn[] hc = {hc0};
      final Point[] lastPoint = {
        startIntersect.get(0)
      }; // re-intersect target (resume tip / origin)
      threads.add(
          Thread.ofVirtual()
              .name("sync-header")
              .start(
                  () -> {
                    long seq = 0;
                    // Points enumerated so far. Tracks ACTUAL points (a tapped-out peer can yield a
                    // partial unit), not seq*unitSize, so the room/target maths stay exact across
                    // header migrations. `seq` still counts UNITS (the reorder-buffer key).
                    long collected = 0;
                    // Consecutive EMPTY rounds (no peer served anything past lastPoint) — bounds
                    // tip
                    // detection so a migrating header terminates at the true network tip (#19).
                    int emptyTipProbes = 0;
                    try {
                      while (collected < maxBlocks && !stop.get()) {
                        inFlight.acquire();
                        long room = maxBlocks - collected;
                        int ask = (int) Math.min(unitSize, room);
                        List<Point> pts;
                        final EraHeaderPoint[] firstHeader = new EraHeaderPoint[1];
                        try {
                          // A-HIGH-06: bounded. A header peer that answers KeepAlive but stops
                          // rolling headers forward used to park this single stream forever (it
                          // paces the whole sync), so nothing ever reached the fetch workers.
                          final int askNow = ask;
                          pts =
                              withDeadline(
                                  deadlinePool,
                                  () -> collectUnit(hc[0].client(), askNow, firstHeader),
                                  headerDeadlineMillis(),
                                  "header collectUnit from " + hc[0].peer());
                        } catch (RuntimeException headerDropped) {
                          // The header peer reset or overran its deadline — reconnect to another
                          // pool
                          // peer, re-intersecting at the last point we produced so the stream
                          // continues with no gap. Closing the mux is also what makes an abandoned
                          // (deadline-overrun) read throw and release its vthread.
                          inFlight.release();
                          closeQuietly(muxes, hc[0].mux());
                          HeaderConn re =
                              openHeader(
                                  List.of(lastPoint[0]),
                                  headerCursor,
                                  scoreboard,
                                  stop::get,
                                  MAX_OPEN_ATTEMPTS_PER_PASS);
                          if (re == null) {
                            Thread.sleep(1000); // no peer right now — back off, then retry the pool
                            continue;
                          }
                          hc[0] = re;
                          muxes.add(re.mux());
                          threads.add(keepAlive(re.mux(), stop));
                          continue;
                        }
                        if (!pts.isEmpty()) {
                          // re-intersect here on a reconnect
                          lastPoint[0] = pts.get(pts.size() - 1);
                          long definedSeq = seq++;
                          Unit unit = new Unit(definedSeq, pts);
                          if (timers.enabled() && firstHeader[0] != null) {
                            timers.unitDefined(
                                definedSeq,
                                SyncUnitTimers.eraName(firstHeader[0].eraArm()),
                                epochSchedule.epochOf(firstHeader[0].slot()),
                                pts.size(),
                                firstHeader[0].slot());
                          }
                          while (!stop.get()
                              && !unitQueue.offer(unit, 200, TimeUnit.MILLISECONDS)) {
                            // retry — stop-aware so a full queue can't wedge shutdown
                          }
                          collected += pts.size();
                          // forward progress resets the tip-confirmation counter
                          emptyTipProbes = 0;
                          // Header-peer upgrade (M8-net #31): every HEADER_UPGRADE_INTERVAL_UNITS,
                          // migrate the header to a decisively-faster known peer (the single header
                          // connection paces the sync — a slow peer measured 21 vs 38 MB/s). Re-
                          // intersect at lastPoint (zero-gap, the drop-reconnect mechanism),
                          // swapping
                          // only once the new connection is open so a failed open leaves the header
                          // on its current peer.
                          if (seq % HEADER_UPGRADE_INTERVAL_UNITS == 0) {
                            List<Peer> top = scoreboard.fastest(1);
                            if (!top.isEmpty()
                                && !top.get(0).equals(hc[0].peer())
                                && shouldUpgradeHeader(
                                    scoreboard.score(hc[0].peer()),
                                    scoreboard.score(top.get(0)),
                                    HEADER_UPGRADE_RATIO)) {
                              HeaderConn up = openHeaderOn(top.get(0), List.of(lastPoint[0]));
                              if (up != null) {
                                closeQuietly(muxes, hc[0].mux());
                                LOG.log(
                                    System.Logger.Level.INFO,
                                    String.format(
                                        "[sync-header] migrated %s:%d -> %s:%d (%.0f MB/s)",
                                        hc[0].peer().host(),
                                        hc[0].peer().port(),
                                        up.peer().host(),
                                        up.peer().port(),
                                        scoreboard.score(up.peer()) / 1e6));
                                hc[0] = up;
                                muxes.add(up.mux());
                                threads.add(keepAlive(up.mux(), stop));
                              }
                            }
                          }
                        } else {
                          inFlight.release(); // acquired a permit but produced no unit this round
                          emptyTipProbes++; // this peer served nothing past lastPoint
                        }
                        // The connected peer served fewer points than asked (an MsgAwaitReply) — it
                        // is at ITS served tip. If that tip is still BELOW maxBlocks (a lagging /
                        // anycast-stale / partial header source, NOT the real chain tip), MIGRATE
                        // the
                        // single header stream to another pool peer and CONTINUE from lastPoint —
                        // re-intersecting there, zero-gap, exactly the drop/upgrade mechanism — so
                        // the pass reaches the requested boundary instead of ending at this peer's
                        // tip and stranding the settled tail for the serial follower (#19: the
                        // single
                        // header stream paced how much of [S, T−k] each pass enumerated; a laggard
                        // or
                        // anycast-stale relay capped it ~45k slots short of the freshest T−k). The
                        // true network tip is concluded — and the stream stops — only after
                        // MAX_HEADER_TIP_CONFIRMATIONS consecutive EMPTY rounds prove no reachable
                        // peer serves past lastPoint. For a to-tip from-genesis run (maxBlocks=MAX)
                        // that bound IS the tip; for a turbo pass (maxBlocks=quorumTip−k) a fresher
                        // peer past lastPoint lets it reach the frontier.
                        if (headerReachedPeerTipBelowTarget(
                            pts.size(), ask, collected, maxBlocks)) {
                          if (emptyTipProbes > MAX_HEADER_TIP_CONFIRMATIONS) {
                            break; // the network tip — no reachable peer serves past lastPoint
                          }
                          HeaderConn re =
                              openHeader(
                                  List.of(lastPoint[0]),
                                  headerCursor,
                                  scoreboard,
                                  stop::get,
                                  MAX_OPEN_ATTEMPTS_PER_PASS);
                          if (re != null) {
                            closeQuietly(muxes, hc[0].mux());
                            hc[0] = re;
                            muxes.add(re.mux());
                            threads.add(keepAlive(re.mux(), stop));
                          } else {
                            Thread.sleep(500); // no peer right now — retry the pool next round
                          }
                        }
                      }
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                    } catch (Throwable t) {
                      fail(failure, stop, t);
                    } finally {
                      closeQuietly(muxes, hc[0].mux());
                      synchronized (lock) {
                        totalUnits[0] = seq;
                        lock.notifyAll();
                      }
                    }
                  }));

      // Fetch workers (M8-net #29): a fixed pool of N worker slots, each maintaining its own
      // BlockFetch connection and RECONNECTING from the peer pool — cycling all discovered peers —
      // whenever its connection drops or stalls. Pull-based: a slow connection simply pulls fewer
      // units, and a dead one is dropped and replaced from the pool, so a long sync keeps N
      // connections live as public relays reset ("pull from as many as possible, drop the slow
      // ones"). The shared cursor spreads the slots across the pool.
      // Turbo-p2p adaptive fetch (lode/plan/turbo-p2p-sync.md): grade peers by delivered BlockFetch
      // throughput (PeerScoreboard) and let each free slot connect to the BEST peer — audition
      // unknowns, then exploit the fastest — with FAST peers allowed several connections
      // (concurrency sizing, #3: parallel single-range connections fill a fast server's BDP), and a
      // churn-proof drop-slow (#5: a slot on a slow peer moves only to a KNOWN-faster free peer).
      // (The `scoreboard` is created above, before the header, so the header stage shares it.)
      AdaptivePeerSelector<Peer> selector = new AdaptivePeerSelector<>(scoreboard);
      // Live per-peer connection count; a peer is available while below MAX_CONNS_PER_PEER.
      ConcurrentHashMap<Peer, AtomicInteger> conns = new ConcurrentHashMap<>();
      for (int slot = 0; slot < fetchConnections; slot++) {
        threads.add(
            startWorker(
                "sync-fetch-" + slot,
                () ->
                    fetchWorker(
                        scoreboard,
                        selector,
                        conns,
                        unitQueue,
                        ready,
                        assigned,
                        storedSeq,
                        lock,
                        totalUnits,
                        stop,
                        muxes,
                        deadlinePool),
                failure,
                stop));
      }
      LOG.log(
          System.Logger.Level.INFO,
          "[from-genesis] fetch worker slots: "
              + fetchConnections
              + " (peer pool "
              + pool.size()
              + "), units in flight at most "
              + inFlightCap
              + " of "
              + unitSize
              + " blocks");

      // Throughput monitor (M8-net #29): every 5s log blk/s + the per-stage queue depths so the
      // bottleneck is visible — an empty unitQueue means the header stage is starving fetch; a full
      // queue with a large reorder buffer means the store is the cap; a full queue with a small
      // buffer means fetch is the cap.
      final int unitQueueCap = 2 * fetchConnections + 2;
      threads.add(
          Thread.ofVirtual()
              .name("sync-monitor")
              .start(
                  () -> {
                    long lastStored = store.storedBlocks();
                    long lastT = System.nanoTime();
                    int ticks = 0;
                    while (!stop.get()) {
                      try {
                        Thread.sleep(5_000);
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                      }
                      long now = System.nanoTime();
                      long stored = store.storedBlocks();
                      double secs = (now - lastT) / 1e9;
                      int reorder;
                      int assignedSize;
                      synchronized (lock) {
                        reorder = ready.size();
                        assignedSize = assigned.size(); // tail-loss diag: in-flight/failed units
                      }
                      LOG.log(
                          System.Logger.Level.INFO,
                          String.format(
                              "[sync-mon] %.0f blk/s | unitQueue=%d/%d reorder=%d assigned=%d"
                                  + " inFlightHeld=%d/%d",
                              (stored - lastStored) / Math.max(secs, 1e-9),
                              unitQueue.size(),
                              unitQueueCap,
                              reorder,
                              assignedSize,
                              // HELD permits = units produced-but-unstored (NOT available — a
                              // prior read
                              // of availablePermits as "held" mistook a healthy caught-up tip [1
                              // held,
                              // 193 free] for a 193 "over-hold" that never existed). held = gap +
                              // 1.
                              inFlightCap - inFlight.availablePermits(),
                              inFlightCap));
                      if (timers.enabled() && ++ticks % 12 == 0) {
                        LOG.log(System.Logger.Level.INFO, timers.summary());
                      }
                      // Turbo-p2p visibility: the curated fast-peer set (top-3 graded throughputs).
                      StringBuilder top = new StringBuilder();
                      for (Peer p : scoreboard.fastest(3)) {
                        top.append(String.format(" %.0fMB/s", scoreboard.score(p) / 1e6));
                      }
                      int distinct = 0;
                      long totalConns = 0;
                      for (AtomicInteger a : conns.values()) {
                        int v = a.get();
                        if (v > 0) {
                          distinct++;
                          totalConns += v;
                        }
                      }
                      LOG.log(
                          System.Logger.Level.INFO,
                          String.format(
                              "[sync-peers] scored=%d peers=%d conns=%d top3:%s",
                              scoreboard.size(), distinct, totalConns, top.isEmpty() ? " -" : top));
                      lastStored = stored;
                      lastT = now;
                    }
                  }));

      // Adaptive pool curator (turbo-p2p #5): every ~POOL_CURATE_INTERVAL drop the slow tail +
      // stalled peers from candidacy and AUDITION fast newcomers from PeerSharing, converging the
      // candidate pool on the fastest servers. Gentle by construction — removes peers from
      // candidacy
      // only (never force-closes a live connection), floors at max(fetchConnections,
      // POOL_MIN_KEEP),
      // never drops an un-auditioned newcomer, and runs every ~45s (not per-fetch) — so it cannot
      // reproduce the earlier per-fetch eviction regression. Refill is best-effort (never fails the
      // sync). NOTE: the A/B shows peer curation is not the throughput lever (header serialization
      // +
      // straggler head-of-line are; lode/plan/turbo-p2p-sync.md) — this completes the design, the
      // throughput win is the scoped intermittency fixes.
      threads.add(
          Thread.ofVirtual()
              .name("sync-pool-curator")
              .start(
                  () -> {
                    while (!stop.get()) {
                      try {
                        Thread.sleep(curateIntervalMillis);
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                      }
                      if (stop.get()) {
                        return;
                      }
                      List<Peer> dropped =
                          pool.curate(
                              scoreboard,
                              POOL_DROP_FRACTION,
                              POOL_MIN_SAMPLES,
                              POOL_STALLED_FAILURES,
                              Math.max(fetchConnections, POOL_MIN_KEEP));
                      int added = 0;
                      try {
                        if (!closedPool) {
                          List<Peer> seeds = pool.candidates();
                          List<PeerEndpoint> seedEndpoints =
                              seeds.subList(0, Math.min(seeds.size(), POOL_REFILL_SEEDS)).stream()
                                  .map(FromGenesisSync::endpoint)
                                  .toList();
                          List<Peer> fresh =
                              poolRefill.apply(seedEndpoints).stream()
                                  .map(FromGenesisSync::peer)
                                  .toList();
                          added = pool.add(fresh);
                        }
                      } catch (RuntimeException refillFailed) {
                        // best-effort: a transient PeerSharing failure must not affect the sync
                      }
                      if (!dropped.isEmpty() || added > 0) {
                        LOG.log(
                            System.Logger.Level.INFO,
                            String.format(
                                "[pool-curate] dropped=%d added=%d pool=%d",
                                dropped.size(), added, pool.size()));
                      }
                    }
                  }));

      // Store stage (this thread): apply units in chain order, DRAINING all contiguous ready units
      // into one big batch per pass (M8-net #29). In the fetch-fast eras (Shelley+, big blocks) the
      // reorder buffer fills, so this hands MultiEraReplay tens of thousands of blocks at once —
      // its
      // parallel decode + parallel witness verify then saturate all cores (per-unit application
      // used
      // only ~2/12), and one fsync per drain replaces one-per-unit (cutting the iowait stalls). The
      // drain is capped to bound the transient decoded-block heap.
      long nextSeq = 0;
      long lastProgressNanos = System.nanoTime();
      boolean wedgeDumped = false;
      try {
        while (true) {
          List<byte[]> batch = new ArrayList<>();
          int units = 0;
          long[] waitByCause = new long[SyncUnitTimers.Cause.values().length];
          long waitTick = System.nanoTime();
          synchronized (lock) {
            while (!ready.containsKey(nextSeq)
                && failure.get() == null
                && !(totalUnits[0] >= 0 && nextSeq >= totalUnits[0])) {
              if (stopRequested.getAsBoolean()) {
                throw new ProtocolException("stopped from outside (shutdown or time budget)");
              }
              // Fix B (head-of-line hedge): if a straggler is stalling the in-order store while
              // later units pile up, re-issue the stuck nextSeq unit to a second (fast) worker —
              // first finish wins (the worker's putIfAbsent dedups). Each straggler is hedged once.
              if (shouldHedge(
                  ready.containsKey(nextSeq),
                  ready.size(),
                  assigned.containsKey(nextSeq),
                  hedged.contains(nextSeq),
                  HEDGE_REORDER_THRESHOLD)) {
                Unit u = assigned.get(nextSeq);
                if (u != null && unitQueue.offer(u)) { // non-blocking re-issue
                  hedged.add(nextSeq);
                }
              }
              // Overdue hedge: the head unit's attempt has run k x the recent median latency.
              Unit headUnit = assigned.get(nextSeq);
              if (headUnit != null) {
                int copies = overdueCopies.getOrDefault(nextSeq, 0);
                long nowHedge = System.nanoTime();
                if (overdueHedge.shouldCopy(nextSeq, copies, nowHedge)
                    && unitQueue.offer(headUnit)) {
                  overdueCopies.put(nextSeq, copies + 1);
                  timers.hedged(nextSeq, copies + 1, overdueHedge.median());
                }
              }
              // Tail-loss diagnostic (M8-net #31 follow-up): if the store has waited a long time
              // for
              // nextSeq with no progress, dump the pipeline state ONCE — is nextSeq assigned (stuck
              // in a fetch) or LOST (gone from queue+assigned+ready, so the store waits forever)?
              if (!wedgeDumped && System.nanoTime() - lastProgressNanos > 20_000_000_000L) {
                wedgeDumped = true;
                List<Long> ak = new ArrayList<>(assigned.keySet());
                Collections.sort(ak);
                LOG.log(
                    System.Logger.Level.INFO,
                    String.format(
                        "[WEDGE] nextSeq=%d inAssigned=%b inReady=%b inHedged=%b | assigned=%d"
                            + " ready=%d unitQueue=%d hedged=%d | assignedKeys(first15)=%s"
                            + " totalUnits=%d",
                        nextSeq,
                        assigned.containsKey(nextSeq),
                        ready.containsKey(nextSeq),
                        hedged.contains(nextSeq),
                        assigned.size(),
                        ready.size(),
                        unitQueue.size(),
                        hedged.size(),
                        ak.subList(0, Math.min(15, ak.size())),
                        totalUnits[0]));
              }
              // #197 NOTE (audited, deliberately NOT converted): this timed Object.wait is safe
              // ONLY because the store stage runs on a PLATFORM thread (FromGenesisSyncMain's main
              // thread / FromGenesisLiveMain's dedicated "fg-sync-writer" platform thread) — the
              // vthread header/fetch workers never wait on `lock`, they only notifyAll. A platform
              // thread's monitor wait cannot pin an FJP carrier. If run() is ever moved onto a
              // virtual thread, convert this to the ReentrantLock/Condition pattern first (see
              // Mempool.awaitChange, 6ca149ab4; RCA
              // lode/reports/2026-07-18-197-wedge-birth-rca.md).
              lock.wait(1000);
              if (timers.enabled()) {
                long now = System.nanoTime();
                SyncUnitTimers.Cause cause =
                    SyncUnitTimers.causeOf(
                        assigned.containsKey(nextSeq), timers.fetching(nextSeq), ready.size());
                waitByCause[cause.ordinal()] += now - waitTick;
                timers.storeWait(cause, now - waitTick);
                waitTick = now;
              }
            }
            // The S row stamps this episode's head wait; the eviction below must cover every
            // unit this drain stores, not just the head, so the drain runs before waitEnded.
            // takeReadyPrefix checks completion BEFORE it drains (see its javadoc).
            int readyLater = ready.size() - 1;
            boolean hedgeNow = overdueHedge.active(System.nanoTime());
            units =
                takeReadyPrefix(failure.get() != null, ready, nextSeq, batch, STORE_DRAIN_UNITS);
            if (units < 0) {
              break;
            }
            if (timers.enabled()) {
              timers.waitEnded(nextSeq, units, waitByCause, readyLater, hedgeNow);
            }
            long stored = nextSeq + units;
            hedged.removeIf(s -> s < stored); // drop hedge marks for the units now stored
            overdueCopies.keySet().removeIf(s -> s < stored);
            storedSeq[0] = stored; // advance the watermark so stale hedge duplicates are dropped
          }
          long busyFrom = System.nanoTime();
          store.applyAndStore(batch);
          timers.storeBusy(System.nanoTime() - busyFrom);
          inFlight.release(units);
          nextSeq += units;
          lastProgressNanos = System.nanoTime(); // progress — reset the wedge-diagnostic timer
          wedgeDumped = false;
        }
      } catch (Throwable t) {
        fail(failure, stop, t);
      }

      stop.set(true);
      synchronized (lock) {
        lock.notifyAll();
      }
      inFlight.release(fetchConnections + 2); // unblock the header if it parked on acquire
      for (Thread t : threads) {
        t.interrupt();
      }
      for (Thread t : threads) {
        join(t);
      }
      Throwable t = failure.get();
      if (t != null) {
        throw new ProtocolException("from-genesis sync failed: " + t, t);
      }
      return new Result(
          store.storedBlocks(), store.chainLinkViolations(), store.witnessViolations());
    } finally {
      for (Mux m : muxes) {
        try {
          m.close();
        } catch (RuntimeException ignored) {
          // closing on the way out
        }
      }
      // A-HIGH-06: the bearers are closed above, so any abandoned (deadline-overrun) read now
      // throws
      // and its vthread exits; shutdownNow also interrupts anything still parked interruptibly.
      deadlinePool.shutdownNow();
    }
  }

  /**
   * Up to this many parallel BlockFetch connections to one (fast) peer — concurrency sizing (#3).
   * Kept low (2): the A/B showed a higher cap over-concentrated onto ~13 peers and halved the
   * aggregate peak (116→62 MB/s); a lower cap keeps more distinct fast peers in rotation.
   */
  private static final int MAX_CONNS_PER_PEER = 2;

  /** A slot upgrades off its peer only to one scoring at least this multiple (a strict win, #5). */
  private static final double UPGRADE_MIN_RATIO = 2.0;

  /** Delivered samples before a peer's score is trusted enough to upgrade away from it. */
  private static final int UPGRADE_MIN_SAMPLES = 4;

  /** Minimum spacing between a worker's upgrade attempts — bounds reconnect churn. */
  private static final long UPGRADE_INTERVAL_NANOS = 15_000_000_000L;

  // Adaptive pool curator (#5) — periodic, gentle pool curation.
  /** How often the curator drops the slow tail + auditions newcomers (~45 s). */
  private static final long POOL_CURATE_INTERVAL_MILLIS = 45_000;

  /** Drop a scored peer below this fraction of the best deliverer (conservative slow-tail). */
  private static final double POOL_DROP_FRACTION = 0.25;

  /** Delivered samples before a peer's score is trusted enough to evict it from candidacy. */
  private static final int POOL_MIN_SAMPLES = 4;

  /** A peer with at least this many failures is "stalled" and dropped from candidacy. */
  private static final long POOL_STALLED_FAILURES = 6;

  /** Never curate the candidate pool below this many peers (floor; also ≥ fetchConnections). */
  private static final int POOL_MIN_KEEP = 32;

  /** Seeds (current pool members) used per PeerSharing refill round. */
  private static final int POOL_REFILL_SEEDS = 8;

  /** Target newcomer count per shallow PeerSharing refill round. */
  private static final int POOL_REFILL_TARGET = 50;

  /**
   * One fetch worker slot (M8-net #29 + turbo-p2p): connect to the best pool peer via {@link
   * AdaptivePeerSelector} over the {@link PeerScoreboard} (audition unknowns, then exploit the
   * fastest; a fast peer may hold several connections — concurrency sizing, #3), pull units,
   * BlockFetch each as a range, unwrap, deposit into the reorder map, and grade the peer by its
   * delivered throughput. On a connection failure the slot penalizes the peer, re-queues its unit,
   * and reconnects to the next-best peer. While running, a slot on a slow peer periodically
   * UPGRADES to a known-faster free peer ({@link AdaptivePeerSelector#upgradeFor}, #5) — a move
   * that is always a strict improvement, so it cannot churn. {@code conns} tracks per-peer
   * connection counts (the concurrency caps); deposits use {@code putIfAbsent} so a re-queue race
   * is harmless.
   */
  private void fetchWorker(
      PeerScoreboard<Peer> scoreboard,
      AdaptivePeerSelector<Peer> selector,
      Map<Peer, AtomicInteger> conns,
      BlockingQueue<Unit> unitQueue,
      Map<Long, List<byte[]>> ready,
      Map<Long, Unit> assigned,
      long[] storedSeq,
      Object lock,
      long[] totalUnits,
      AtomicBoolean stop,
      Set<Mux> muxes,
      ExecutorService deadlinePool) {
    Mux mux = null;
    BlockFetchClient bf = null;
    Peer peer = null;
    Unit current = null;
    long lastUpgrade = System.nanoTime();
    try {
      while (!stop.get()) {
        if (mux == null) {
          PeerConn conn = openBestPeer(scoreboard, selector, conns);
          if (conn == null) {
            Thread.sleep(500); // no peer connectable this pass — back off, then retry the pool
            continue;
          }
          mux = conn.mux();
          peer = conn.peer();
          muxes.add(mux); // A-HIGH-06: registered so shutdown closes (and unblocks) this bearer
          bf = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
          keepAlive(mux, stop);
        }
        current = unitQueue.poll(200, TimeUnit.MILLISECONDS);
        if (current == null) {
          synchronized (lock) {
            if (totalUnits[0] >= 0 && unitQueue.isEmpty()) {
              return; // clean exit: all units produced and taken
            }
          }
          continue;
        }
        boolean stale;
        synchronized (lock) {
          stale = alreadyStored(current.seq(), storedSeq[0]); // a hedge duplicate already stored
          if (!stale) {
            assigned.put(
                current.seq(), current); // Fix B: in-flight, so the store can hedge a straggler
          }
        }
        if (stale) {
          current = null;
          continue; // don't fetch a stale hedge duplicate
        }
        long t0 = System.nanoTime();
        String timedPeer = peer.host() + ":" + peer.port();
        timers.fetchStart(current.seq(), timedPeer);
        overdueHedge.attemptStarted(current.seq(), t0);
        try {
          // A-HIGH-06: bounded. The BlockFetch receive is untimed and this sync's own KeepAlive
          // prober keeps the bearer's bytes flowing, so a peer that answers KeepAlive but stops
          // serving blocks used to hold this slot forever — permanently costing the sync one of its
          // N fetch connections (and wedging it once every slot was so held). On an overrun the
          // catch below penalizes the peer, hands the unit back to any slot, and closes the mux —
          // which both surrenders the slot and unblocks the abandoned read.
          final BlockFetchClient fetch = bf;
          final Unit unit = current;
          List<byte[]> raw =
              withDeadline(
                  deadlinePool,
                  () ->
                      fetch.fetchRange(
                          unit.points().get(0),
                          unit.points().get(unit.points().size() - 1),
                          unit.points().size()),
                  fetchDeadlineMillis(),
                  "block-fetch unit " + unit.seq() + " from " + peer);
          // A peer that serves FEWER blocks than the unit's points (a partial range, or NoBlocks
          // because it lacks the range / sits on a fork) must be RETRIED on another peer —
          // depositing
          // the short result would store a chain GAP: the next unit can't link, so the store
          // records
          // a chain-link violation AND ~a unit's worth of blocks is lost (the M8-net #31 tail-loss
          // bug). Throw into the failure path below (penalize the peer + re-queue the unit).
          if (!fetchedAllBlocks(raw.size(), current.points().size())) {
            throw new ProtocolException(
                "short block-fetch range from "
                    + peer
                    + ": got "
                    + raw.size()
                    + " of "
                    + current.points().size()
                    + " blocks — retry on another peer");
          }
          long elapsed = System.nanoTime() - t0;
          long bytes = 0;
          List<byte[]> bare = new ArrayList<>(raw.size());
          for (byte[] b : raw) {
            bytes += b.length;
            bare.add(unwrap(b));
          }
          timers.fetchEnd(current.seq(), timedPeer, elapsed, raw.size(), bytes, "ok");
          overdueHedge.recordOk(elapsed);
          overdueHedge.attemptEnded(current.seq(), t0);
          // A-HIGH-07: bind the served run to the points we asked for (endpoints; the store's
          // fail-closed chain-link check covers the interior), so a peer cannot substitute a
          // same-length run off a fork into the permanent store.
          verifyServedRange(bare, current.points(), peer);
          scoreboard.recordFetch(peer, bytes, elapsed); // grade this peer's delivered throughput
          synchronized (lock) {
            // Only the first finisher of a not-yet-stored unit deposits — a hedge loser or a stale
            // duplicate is dropped, so no orphan piles in the reorder buffer
            // (Regression_hedge_orphan_reorder).
            if (acceptDeposit(
                assigned.remove(current.seq()) != null, current.seq(), storedSeq[0])) {
              ready.putIfAbsent(current.seq(), bare);
              lock.notifyAll();
            }
          }
          current = null;
          // Drop-slow as a strict UPGRADE (#5): if this peer has proven slow and a known-faster
          // free
          // peer exists, move to it. Rate-limited; upgradeFor returns empty unless the target is
          // clearly faster, so a move can never churn into another slow/unknown peer (the failure
          // mode the earlier aggressive eviction hit).
          long now = System.nanoTime();
          if (now - lastUpgrade > UPGRADE_INTERVAL_NANOS
              && scoreboard
                  .stats(peer)
                  .map(s -> s.samples() >= UPGRADE_MIN_SAMPLES)
                  .orElse(false)) {
            lastUpgrade = now;
            Optional<Peer> up =
                selector.upgradeFor(
                    peer,
                    pool.candidates(),
                    p -> connCount(conns, p),
                    MAX_CONNS_PER_PEER,
                    UPGRADE_MIN_RATIO);
            if (up.isPresent()) {
              Mux m2 = openOrNull(up.get(), 5_000);
              if (m2 != null) {
                release(conns, peer);
                closeQuietly(muxes, mux);
                peer = up.get();
                acquire(conns, peer);
                mux = m2;
                muxes.add(mux);
                bf = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
                keepAlive(mux, stop);
              }
            }
          }
        } catch (RuntimeException connErr) {
          // This connection died/stalled (A-HIGH-06: including a deadline overrun): penalize the
          // peer, hand the unit back for any slot, drop the connection, and reconnect to the
          // next-best pool peer next iteration. Stop-aware offer (not a blocking put) so a full
          // queue under a mass reset can't wedge it. The unit MUST be re-queued even on an overrun
          // —
          // that is what makes the stalled peer surrender its work rather than swallow it — and the
          // unit stays in `assigned` until re-polled, so the store's wedge diagnostic still reads
          // it as in-flight rather than lost.
          scoreboard.recordFailure(peer);
          if (current != null) {
            overdueHedge.attemptEnded(current.seq(), t0);
            String m = String.valueOf(connErr.getMessage());
            timers.fetchEnd(
                current.seq(),
                timedPeer,
                System.nanoTime() - t0,
                0,
                0,
                m.contains("short block-fetch")
                    ? "short"
                    : m.contains("deadline") || m.contains("overran") ? "deadline" : "error");
            while (!stop.get() && !unitQueue.offer(current, 200, TimeUnit.MILLISECONDS)) {
              // retry
            }
            current = null;
          }
          release(conns, peer);
          closeQuietly(muxes, mux); // also unblocks an abandoned (overrun) read on this bearer
          mux = null;
          bf = null;
          peer = null;
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      if (peer != null) {
        release(conns, peer);
      }
      closeQuietly(muxes, mux);
    }
  }

  /** A connected pool peer: the {@link Peer} and its mux, so a worker can grade + release it. */
  private record PeerConn(Peer peer, Mux mux) {}

  /**
   * Open a connection to the best available pool peer (turbo-p2p): audition an un-scored peer if
   * any, else exploit the highest-scoring, considering only peers below {@link #MAX_CONNS_PER_PEER}
   * connections (so a fast peer can take several — concurrency sizing) and skipping peers
   * tried-and-failed this pass. A peer that fails to connect is penalized. {@code null} if none
   * connected this pass (the caller backs off and retries). Increments the chosen peer's count.
   */
  private PeerConn openBestPeer(
      PeerScoreboard<Peer> scoreboard,
      AdaptivePeerSelector<Peer> selector,
      Map<Peer, AtomicInteger> conns) {
    Set<Peer> tried = new HashSet<>();
    ToIntFunction<Peer> cc = p -> tried.contains(p) ? Integer.MAX_VALUE : connCount(conns, p);
    List<Peer> candidates = pool.candidates(); // snapshot of the live (curated) pool
    int limit = Math.min(candidates.size(), MAX_OPEN_ATTEMPTS_PER_PASS);
    for (int i = 0; i < limit; i++) {
      Optional<Peer> pick = selector.next(candidates, cc, MAX_CONNS_PER_PEER);
      if (pick.isEmpty()) {
        return null; // every peer at its connection cap or already tried this pass
      }
      Peer peer = pick.get();
      tried.add(peer);
      Mux m = openOrNull(peer, 5_000);
      if (m != null) {
        acquire(conns, peer);
        return new PeerConn(peer, m);
      }
      scoreboard.recordFailure(peer); // couldn't connect — penalize so it ranks lower next pass
    }
    return null;
  }

  /** Current connection count for {@code peer} (0 if none). */
  private static int connCount(Map<Peer, AtomicInteger> conns, Peer peer) {
    AtomicInteger a = conns.get(peer);
    return a == null ? 0 : a.get();
  }

  /** Register a new connection to {@code peer} (concurrency sizing). */
  private static void acquire(Map<Peer, AtomicInteger> conns, Peer peer) {
    conns.computeIfAbsent(peer, k -> new AtomicInteger()).incrementAndGet();
  }

  /** Release a connection to {@code peer} (never below zero). */
  private static void release(Map<Peer, AtomicInteger> conns, Peer peer) {
    AtomicInteger a = conns.get(peer);
    if (a != null) {
      a.updateAndGet(v -> v > 0 ? v - 1 : 0);
    }
  }

  static void closeQuietly(Mux mux) {
    if (mux != null) {
      try {
        mux.close();
      } catch (RuntimeException ignored) {
        // closing on the way out / after a failure
      }
    }
  }

  /**
   * A-HIGH-06: deregister a bearer from the run's live-mux registry, then close it. Every
   * open/replace site pairs {@code muxes.add} with this, so the registry tracks exactly the LIVE
   * bearers — the shutdown sweep closes them all (unblocking any abandoned untimed read) and a
   * multi-hour sync's reconnects cannot accumulate dead muxes.
   */
  private static void closeQuietly(Set<Mux> live, Mux mux) {
    if (mux != null) {
      live.remove(mux);
    }
    closeQuietly(mux);
  }

  /**
   * A header (ChainSync) connection: its mux + client, kept together so a reconnect can replace it.
   */
  private record HeaderConn(Peer peer, Mux mux, ChainSyncClient client) {}

  /**
   * Open a header (ChainSync) connection on the first pool peer that connects AND accepts {@code
   * intersect}, consuming the initial RollBackward so the stream is positioned to roll forward;
   * {@code null} if none of the pool accepted this pass (the caller backs off / fails). Peers are
   * tried KNOWN-FAST first (graded by fetch throughput), then unscored cold peers round-robined via
   * the shared cursor so a cold start still spreads reconnects across the pool ({@link
   * #headerCandidateOrder}, M8-net #29/#31).
   */
  private HeaderConn openHeader(
      List<Point> intersect,
      AtomicInteger cursor,
      PeerScoreboard<Peer> scoreboard,
      BooleanSupplier stop,
      int maxAttempts) {
    List<Peer> candidates = pool.candidates(); // snapshot of the live (curated) pool
    return firstOpened(
        headerCandidateOrder(candidates, scoreboard, cursor.getAndIncrement()),
        maxAttempts,
        stop,
        cand -> openHeaderOn(cand, intersect));
  }

  /**
   * ZD24: the stop signal for the header walk — the run's own flag or the external request, so an
   * external stop also ends the initial walk (the local flag alone is still false then).
   */
  static java.util.function.BooleanSupplier stopOrRequested(
      java.util.concurrent.atomic.AtomicBoolean stop,
      java.util.function.BooleanSupplier external) {
    return () -> stop.get() || external.getAsBoolean();
  }

  /**
   * ZD24: walk {@code order} trying {@code open} on each candidate until one yields a non-null
   * result, but stop at once when {@code stop} is set and give up after {@code maxAttempts}
   * candidates. Each failed attempt can cost a full connect timeout (15 s), so an unbounded walk
   * over a pool of hundreds of dead relays stalled the single header stream — and shutdown — for
   * hours. The caller backs off and retries the pool on {@code null}.
   */
  static <P, R> R firstOpened(
      List<P> order, int maxAttempts, BooleanSupplier stop, Function<P, R> open) {
    int attempts = 0;
    for (P cand : order) {
      if (stop.getAsBoolean() || attempts >= maxAttempts) {
        return null;
      }
      attempts++;
      R r = open.apply(cand);
      if (r != null) {
        return r;
      }
    }
    return null;
  }

  /** Intersect, then consume the cursor's initial RollBackward (to the intersect point). */
  private static boolean openIntersect(ChainSyncClient c, List<Point> intersect) {
    if (c.findIntersect(intersect) instanceof ChainSyncMessage.IntersectFound) {
      c.requestNext();
      return true;
    }
    return false;
  }

  /**
   * Open a header connection on a SPECIFIC peer that accepts {@code intersect} (the header-peer
   * upgrade path, M8-net #31), {@code null} if it doesn't connect or refuses the intersection.
   */
  private HeaderConn openHeaderOn(Peer peer, List<Point> intersect) {
    Mux m = openOrNull(peer, 15_000);
    if (m == null) {
      return null;
    }
    ChainSyncClient c = new ChainSyncClient(m.channel(MiniProtocolId.CHAIN_SYNC));
    try {
      ExecutorService bound = openDeadlinePool;
      long deadline = openDeadlineMillis;
      boolean found =
          bound != null && deadline > 0
              ? withDeadline(bound, () -> openIntersect(c, intersect), deadline, "header intersect")
              : openIntersect(c, intersect);
      if (found) {
        return new HeaderConn(peer, m, c);
      }
    } catch (RuntimeException dropped) {
      // peer dropped mid-handshake — caller tries the next
    }
    closeQuietly(m); // AD76: a throwing close on a broken bearer must not escape the peer walk
    return null;
  }

  /**
   * Collect up to {@code n} ordered points with CONTINUOUS pipelining (Fix A1): keep up to {@link
   * #CHAINSYNC_PIPELINE} {@code MsgRequestNext} in flight at <em>all</em> times — top up on every
   * reply rather than draining and refilling per fixed batch — so the connection never idles
   * between rounds (the batched 500-drain-500-refill left the pipe empty while replies were
   * processed, which is part of why the header stage paced the whole sync). Total sent never
   * exceeds {@code n} (so no point is fetched-but-discarded), and at the peer's tip (the first
   * non-RollForward) it stops requesting and drains the outstanding replies. Returns fewer than
   * {@code n} at the tip.
   */
  /**
   * Collects one unit's points and, when {@code firstHolder} is non-null, records the first
   * header's decoded point there so the caller can stamp the unit's era/epoch without decoding
   * twice.
   */
  private List<Point> collectUnit(ChainSyncClient cs, int n, EraHeaderPoint[] firstHolder) {
    ChainSyncSource src =
        new ChainSyncSource() {
          @Override
          public void sendRequestNext() {
            cs.sendRequestNext();
          }

          @Override
          public ChainSyncMessage receiveNext() {
            return cs.receiveNext();
          }
        };
    return collectUnit(
        src,
        n,
        CHAINSYNC_PIPELINE,
        rf -> {
          EraHeaderPoint p = EraHeaderPoint.fromNs8Header(rf.header(), byronSlotsPerEpoch);
          if (firstHolder != null && firstHolder[0] == null) {
            firstHolder[0] = p;
          }
          return new Point(p.slot(), p.headerHash());
        });
  }

  /**
   * The pipelined point collector: prime up to {@code pipeline} {@code MsgRequestNext}, then on
   * each {@link ChainSyncMessage.RollForward} add its point ({@code toPoint}) and top up (keeping
   * &le;{@code pipeline} in flight, never exceeding {@code n} total). At the peer's <b>tip</b> —
   * the first non-RollForward reply (e.g. {@code MsgAwaitReply}) — it returns the points gathered
   * so far (fewer than {@code n}). {@code public static} so the tip-drain control flow is
   * unit-testable with a scripted {@link ChainSyncSource} (no live mux) — matching {@link
   * #fetchedAllBlocks} etc.
   */
  public static List<Point> collectUnit(
      ChainSyncSource src,
      int n,
      int pipeline,
      Function<ChainSyncMessage.RollForward, Point> toPoint) {
    List<Point> pts = new ArrayList<>(Math.min(n, 4096));
    int depth = Math.min(pipeline, n);
    int sent = 0;
    int received = 0;
    for (; sent < depth; sent++) {
      src.sendRequestNext(); // prime: up to `depth` requests in flight
    }
    while (received < sent) {
      ChainSyncMessage m = src.receiveNext();
      received++;
      if (m instanceof ChainSyncMessage.RollForward rf) {
        pts.add(toPoint.apply(rf));
        if (sent < n && sent - received < depth) {
          src.sendRequestNext(); // top up: keep ~`depth` in flight, never exceeding `n` total
          sent++;
        }
      } else {
        // The peer's tip — the first non-RollForward is MsgAwaitReply (an *intermediate* reply: the
        // peer then sends nothing until the chain extends, chain-sync MustReply) or a RollBackward.
        // STOP and return the points gathered so far; we must NOT keep draining the remaining
        // outstanding pipelined requests — the peer will not answer them, so receiveNext blocks the
        // header forever and it never returns the (partial) final unit (the tail-wedge, RCA:
        // from-genesis-tail-wedge-rca.md). The orphaned pipelined requests are harmless: the header
        // offers a short/empty unit, the producer loop breaks, and the mux is closed on exit, so
        // their (never-arriving) replies are never read.
        break;
      }
    }
    return pts;
  }

  /**
   * A minimal chain-sync send/receive seam for {@link #collectUnit(ChainSyncSource, int, int,
   * Function)} — a one-line adapter over {@link ChainSyncClient} in production, and a scripted fake
   * in tests, so the pipelined tip-drain control flow can be exercised without a live mux.
   */
  public interface ChainSyncSource {
    void sendRequestNext();

    ChainSyncMessage receiveNext();
  }

  private Mux connect(Peer peer, int timeoutMs) {
    // DRY-2: PeerConnector's onConnected hook fires right after the TCP connect returns (before
    // the handshake negotiates) — the same point the latency scorecard measured inline before.
    try {
      return PeerConnector.connect(
              peer.host(),
              peer.port(),
              timeoutMs,
              networkMagic,
              ns -> connectLatencySink.accept(peer, ns))
          .mux();
    } catch (PeerConnectionException e) {
      throw new ProtocolException("handshake refused by " + peer + ": " + e.result());
    }
  }

  /**
   * Connect+handshake, or {@code null} (logged) if the peer can't be reached — for pool draining.
   */
  private Mux openOrNull(Peer peer, int timeoutMs) {
    try {
      return connect(peer, timeoutMs);
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "[peer] " + peer + " skipped: " + e.getMessage());
      return null;
    }
  }

  /**
   * The ChainSync intersect points to (re)start the header stream from: the stored tip when
   * resuming (so the stream yields only new blocks), else {@link Point#ORIGIN} for a fresh store.
   * Package-private and pure for unit testing (M8-net #28).
   */
  static List<Point> resumeIntersect(Optional<Point> resumePoint) {
    return resumePoint.map(p -> List.<Point>of(p)).orElse(List.of(Point.ORIGIN));
  }

  /**
   * One store-stage pass after the wait loop: decide stop-or-store, then drain. Returns {@code -1}
   * when the loop is finished (a failure was recorded, or the head unit {@code nextSeq} is not
   * ready, which after the wait means the header is done and everything was consumed); otherwise
   * drains the contiguous ready prefix (at most {@code cap} units) into {@code batch} and returns
   * the unit count.
   *
   * <p>Order is load-bearing: the checks run BEFORE the drain. A partial drain removes the head from
   * {@code ready}, so checking afterwards mistakes progress for completion, drops the batch and
   * exits with nothing stored (53cf67cdd reorder, fixed in af75bd9be).
   */
  static int takeReadyPrefix(
      boolean failed, Map<Long, List<byte[]>> ready, long nextSeq, List<byte[]> batch, int cap) {
    if (failed || !ready.containsKey(nextSeq)) {
      return -1;
    }
    int units = 0;
    while (units < cap && ready.containsKey(nextSeq + units)) {
      batch.addAll(ready.remove(nextSeq + units));
      units++;
    }
    return units;
  }

  /**
   * Whether the store should hedge (re-fetch) the head-of-line unit {@code nextSeq} (Fix B): it is
   * not yet ready, at least {@code threshold} later units have piled in the reorder buffer (so a
   * straggler is stalling the in-order store), the unit is currently assigned to a worker (there is
   * something to re-fetch), and it has not already been hedged. Pure for unit testing.
   */
  static boolean shouldHedge(
      boolean nextReady,
      int reorderSize,
      boolean nextAssigned,
      boolean alreadyHedged,
      int threshold) {
    return !nextReady && reorderSize >= threshold && nextAssigned && !alreadyHedged;
  }

  /**
   * Whether {@code seq} has already been applied by the store (so it is a stale hedge duplicate).
   */
  public static boolean alreadyStored(long seq, long storedSeq) {
    return seq < storedSeq;
  }

  /**
   * Whether a fetched unit should be deposited into the reorder buffer (Fix B, {@code
   * Regression_hedge_orphan_reorder}): only the <b>first finisher</b> of a <b>not-yet-stored</b>
   * unit. A hedge loser ({@code firstFinisher == false} — its seq's {@code assigned} entry was
   * already removed by the winner) or a stale duplicate ({@code seq < storedSeq} — the unit was
   * already stored and the store advanced past it) is dropped, so a hedge race can never re-add an
   * orphan that would never be drained (the leak that piled the reorder buffer to ~1460).
   */
  public static boolean acceptDeposit(boolean firstFinisher, long seq, long storedSeq) {
    return firstFinisher && !alreadyStored(seq, storedSeq);
  }

  /**
   * Whether a BlockFetch delivered the whole requested range (M8-net #31 tail-loss fix): the number
   * of blocks returned must equal the unit's point count. A peer serving FEWER (a partial range, or
   * {@code NoBlocks} because it lacks the range / is on a fork) is a failed fetch to retry on
   * another peer — depositing a short result stores a chain GAP (a chain-link violation + lost
   * blocks). {@code collectBatch} already rejects MORE than requested, so in practice this guards
   * the short case. Pure for unit testing.
   */
  public static boolean fetchedAllBlocks(int fetchedCount, int expectedCount) {
    return fetchedCount == expectedCount;
  }

  /**
   * The order in which to try peers when (re)connecting the header stream (M8-net #31, header-pace
   * fix): KNOWN-FAST peers first (those the {@code scoreboard} has graded with positive throughput,
   * fastest first — exploit the fetch grading, since a fast fetch peer is a fast header peer), then
   * the unscored cold peers, round-robined by {@code rotation} so a cold start (empty scoreboard)
   * still cycles the pool — a stalled peer can't wedge startup. Pure for unit testing.
   */
  static <P> List<P> headerCandidateOrder(
      List<P> candidates, PeerScoreboard<P> scoreboard, long rotation) {
    if (candidates.isEmpty()) {
      return List.of();
    }
    // One live read per candidate: workers update scores while this sorts, and a key that moves
    // mid-sort can make TimSort throw "Comparison method violates its general contract".
    java.util.Map<P, Double> snap = new java.util.HashMap<>();
    List<P> scored = new ArrayList<>();
    List<P> unscored = new ArrayList<>();
    for (P p : candidates) {
      double sc = scoreboard.score(p);
      snap.put(p, sc);
      if (sc > 0.0) {
        scored.add(p);
      } else {
        unscored.add(p);
      }
    }
    scored.sort(Comparator.comparingDouble((P p) -> snap.get(p)).reversed());
    if (unscored.size() > 1) {
      Collections.rotate(unscored, -Math.floorMod((int) rotation, unscored.size()));
    }
    List<P> order = new ArrayList<>(candidates.size());
    order.addAll(scored);
    order.addAll(unscored);
    return order;
  }

  /**
   * Whether to migrate the header stream from its current peer to the fastest known peer (M8-net
   * #31): only when that peer is decisively faster — {@code bestScore ≥ minRatio × currentScore}
   * and something is actually graded ({@code bestScore > 0}). The header peer is usually NOT
   * fetch-graded (score 0), so any known-fast peer wins; the ratio is the churn guard against
   * swapping for a marginal gain. Pure for unit testing.
   */
  static boolean shouldUpgradeHeader(double currentScore, double bestScore, double minRatio) {
    return bestScore > 0.0 && bestScore >= minRatio * currentScore;
  }

  /**
   * Whether the header stream, having collected {@code got} of the {@code asked} points for a unit
   * from its current peer, has reached that peer's served tip while still BELOW the requested
   * {@code maxBlocks} — so the stream must MIGRATE to another pool peer and continue from its last
   * point, rather than end the pass here (turbo coverage, #19). {@code got < asked} is the tap-out
   * signal ({@link #collectUnit} returns early on the peer's {@code MsgAwaitReply}); {@code
   * collected < maxBlocks} confirms the requested settled boundary — the quorum {@code T−k} for a
   * turbo residue pass, {@code Long.MAX_VALUE} for a to-tip from-genesis run — is not yet reached.
   * When true but no reachable peer serves anything past the last point (a bounded run of empty
   * rounds), that IS the network tip and the stream stops; otherwise it migrates and continues.
   * Pure for unit testing.
   */
  static boolean headerReachedPeerTipBelowTarget(
      int got, int asked, long collected, long maxBlocks) {
    return got < asked && collected < maxBlocks;
  }

  private static void fail(AtomicReference<Throwable> failure, AtomicBoolean stop, Throwable t) {
    failure.compareAndSet(null, t);
    stop.set(true);
  }

  /**
   * ZD100: run a stage body and route anything it throws (an {@link Error} included) into the
   * run's failure path. A fetch worker killed by an Error used to die silently, stranding its unit
   * and leaving the store waiting forever; now the run stops and reports the cause.
   */
  static void failOnThrowable(
      Runnable body, AtomicReference<Throwable> failure, AtomicBoolean stop) {
    try {
      body.run();
    } catch (Throwable t) {
      fail(failure, stop, t);
    }
  }

  /** ZD100: start a virtual-thread stage whose Throwable (Error included) fails the run. */
  static Thread startWorker(
      String name, Runnable body, AtomicReference<Throwable> failure, AtomicBoolean stop) {
    return Thread.ofVirtual().name(name).start(() -> failOnThrowable(body, failure, stop));
  }

  private static void join(Thread t) {
    try {
      t.join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** A KeepAlive prober pinging every 20 s until {@code stop} — keeps a connection live. */
  private static Thread keepAlive(Mux mux, AtomicBoolean stop) {
    KeepAliveClient ka = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
    return Thread.ofVirtual()
        .name("sync-keepalive")
        .start(() -> keepAliveLoop(ka::probe, stop::get, KEEP_ALIVE_INTERVAL_MILLIS, mux::close));
  }

  /**
   * The keep-alive schedule: probe <b>immediately</b> (so the peer keeps us hot from t=0 — a
   * delayed first probe leaves a fresh connection looking idle during its opening window, the
   * convention this codebase's {@code periodicKeepAlive} already follows), then probe every {@code
   * intervalMillis} until {@code stop} flips or the channel goes away. Parameterised over the probe
   * so the timing is unit-testable without a live mux.
   */
  static void keepAliveLoop(
      java.util.function.IntConsumer probe,
      java.util.function.BooleanSupplier stop,
      long intervalMillis) {
    keepAliveLoop(probe, stop, intervalMillis, null);
  }

  static void keepAliveLoop(
      java.util.function.IntConsumer probe,
      java.util.function.BooleanSupplier stop,
      long intervalMillis,
      Runnable closeOnFailure) {
    int cookie = 0;
    boolean failed = false;
    try {
      probe.accept(cookie++ & 0xffff); // immediate — do not wait a full interval first
      while (!stop.getAsBoolean()) {
        Thread.sleep(intervalMillis);
        if (stop.getAsBoolean()) {
          return;
        }
        probe.accept(cookie++ & 0xffff);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException e) {
      failed = true;
      // connection going away — the main stages report the real cause
    } finally {
      if (failed && closeOnFailure != null) {
        closeOnFailure.run();
      }
    }
  }

  /**
   * A-HIGH-06: run {@code call} with a wall-clock deadline, on {@code pool}'s own thread, and throw
   * a {@link ProtocolException} when it overruns — the bounded receive the untimed mini-protocol
   * reads lack. The overrunning read is <b>abandoned, not cancelled</b>: {@code MuxChannel.receive}
   * parks in {@code awaitUninterruptibly}, so an interrupt cannot break it; the caller's error path
   * closes that bearer, which is what finally makes the abandoned reader throw and die. So the
   * caller MUST close the mux on this exception (both call sites do) — that is also what surrenders
   * the fetch slot.
   *
   * <p>A {@link RuntimeException} the call itself threw is rethrown unchanged, so the existing
   * penalize-peer / re-queue-unit / reconnect path sees a normal connection failure.
   *
   * <p>Package-visible + executor-injected so the deadline behaviour is unit-testable without a
   * live peer.
   */
  static <T> T withDeadline(
      ExecutorService pool, Callable<T> call, long deadlineMillis, String what) {
    Future<T> f = pool.submit(call);
    try {
      return f.get(deadlineMillis, TimeUnit.MILLISECONDS);
    } catch (TimeoutException overran) {
      throw new ProtocolException(
          what
              + " exceeded its "
              + deadlineMillis
              + " ms deadline (keepalive-masked stall) — abandoning the read and surrendering the"
              + " slot (A-HIGH-06)");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new ProtocolException(what + " interrupted");
    } catch (ExecutionException failed) {
      Throwable cause = failed.getCause();
      if (cause instanceof Error error) {
        throw error; // ZD99: a terminal Error must not be rewrapped into a retryable exception
      }
      if (cause instanceof RuntimeException runtime) {
        throw runtime; // the call's own failure — the caller's normal connection-error path
      }
      throw new ProtocolException(what + " failed: " + cause, cause);
    }
  }

  /**
   * A-HIGH-07: bind a served BlockFetch range to the points we actually asked for. The store's (now
   * fail-closed) chain-link check proves the batch is internally continuous; anchoring the FIRST
   * and LAST block to the requested endpoints proves it is the requested run of OUR chain rather
   * than a same-length run a peer substituted from a fork. Two hashes per unit, so it costs nothing
   * on the bulk path. Throws {@link ProtocolException} — the worker's normal penalize + re-queue +
   * reconnect path — on a mismatch. {@code bare} must be the unwrapped era-tagged blocks, in served
   * order.
   */
  static void verifyServedRange(List<byte[]> bare, List<Point> requested, Object peer) {
    checkServedEndpoint(bare.get(0), requested.get(0), "first", peer);
    checkServedEndpoint(
        bare.get(bare.size() - 1), requested.get(requested.size() - 1), "last", peer);
  }

  private static void checkServedEndpoint(byte[] block, Point want, String which, Object peer) {
    byte[] got = ChainStore.headerHashOf(block);
    if (!Arrays.equals(got, want.hash())) {
      throw new ProtocolException(
          "block-fetch range from "
              + peer
              + " does not match the requested points: its "
              + which
              + " block hashes to "
              + HexFormat.of().formatHex(got, 0, Math.min(8, got.length))
              + " but we asked for "
              + HexFormat.of().formatHex(want.hash(), 0, Math.min(8, want.hash().length))
              + " at slot "
              + want.slotNo()
              + " — retry on another peer");
    }
  }

  /** BlockFetch delivers blocks as {@code #6.24(bstr .cbor block)}; unwrap to the bare block. */
  static byte[] unwrap(byte[] block) {
    CborReader r = new CborReader(MemorySegment.ofArray(block));
    return r.peekMajorType() == 6 ? r.readCborInCbor().toArray(ValueLayout.JAVA_BYTE) : block;
  }
}
