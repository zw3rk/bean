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

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.network.protocols.handshake.PeerConnectionException;
import com.zw3rk.bean.network.protocols.handshake.PeerConnector;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Consumer;
import java.util.function.LongUnaryOperator;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The fetch engine of the settled catch-up stage ({@link SettledCatchUpBoot}; see
 * lode/plan/2026-10-07-fast-sync-node-default.md).
 *
 * <p>A node that boots from a {@code --snapshot} at point <b>S</b> when the network is at tip
 * <b>T</b> otherwise hands the whole {@code (S, T]} gap to the serial live follower. This engine
 * fetches the <b>settled</b> span {@code [S, T−k]} instead: it probes the peers for a quorum tip,
 * streams headers from one peer, fetches the bodies from all peers in parallel ranges, restores
 * chain order, and hands each in-order batch to a {@link SyncStore}. It checks and applies nothing
 * itself: the store ({@link SettledCatchUpStore}) runs the follower's own checks and the composed
 * core sink. The volatile tail {@code (T−k, T]} is never fetched here; the follower takes it.
 *
 * <p>Because T advances while the engine runs, the catch-up {@linkplain #catchUpLoop iterates}:
 * after a pass it re-probes and, if a further unit of blocks has settled, runs again; once the
 * newly-settled residue is below a unit it hands off. It reuses {@link FromGenesisSync}'s per-peer
 * connection cap and its hedge/reconnect machinery, so a peer that dies or does not serve the span
 * mid-run is retried and a short pass hands off what it fetched rather than spinning.
 *
 * <p><b>The fetch set is closed.</b> Every pass runs {@link FromGenesisSync} with {@link
 * FromGenesisSync#withClosedPool()}: headers and bodies come only from the follow set the operator
 * configured. That is {@code --peers}, or, when {@code --ledger-peers N} is set, the governor set
 * that replaces it (roots first, then public ledger-pool relays). The engine's pool curator does
 * not ask PeerSharing for newcomers and the harvested ledger relays are ignored. (Without this the
 * curator, every 45 s, would dial public peers returned by PeerSharing.) If discovery in the stage
 * is wanted later, tie it to {@code --ledger-peers}.
 */
public final class TurboResidueCatchUp {

  private static final System.Logger LOG = System.getLogger(TurboResidueCatchUp.class.getName());

  /**
   * What bounds and observes a run (review R1, R5, R6 of the fast-sync plan). {@link #NONE} is the
   * old behaviour, kept for the tests that drive the engine alone.
   *
   * @param stopReason returns a reason (shutdown, budget) once the run must stop, else null
   * @param minPeers the number of distinct peers that must answer the tip probe; below it the run
   *     does not start
   * @param probeDeadlineMillis the deadline of every probe and every boundary confirmation
   * @param quorumTipSink told each quorum tip before any block of the pass is stored (R1)
   */
  public record Guards(
      Supplier<String> stopReason,
      int minPeers,
      long probeDeadlineMillis,
      Consumer<Tip> quorumTipSink) {
    public static final Guards NONE = new Guards(() -> null, 1, 15_000L, tip -> {});
  }

  /** Configuration for one snapshot-residue catch-up. */
  public record Config(
      List<FromGenesisSync.Peer> peers,
      long networkMagic,
      long byronSlotsPerEpoch,
      int unitSize,
      int fetchConnections,
      long securityParam,
      int maxPasses,
      Guards guards) {

    /** The engine alone, without guards (the form the engine tests use). */
    public Config(
        List<FromGenesisSync.Peer> peers,
        long networkMagic,
        long byronSlotsPerEpoch,
        int unitSize,
        int fetchConnections,
        long securityParam,
        int maxPasses) {
      this(
          peers,
          networkMagic,
          byronSlotsPerEpoch,
          unitSize,
          fetchConnections,
          securityParam,
          maxPasses,
          Guards.NONE);
    }

    /** The same configuration with {@code guards}. */
    public Config withGuards(Guards g) {
      return new Config(
          peers,
          networkMagic,
          byronSlotsPerEpoch,
          unitSize,
          fetchConnections,
          securityParam,
          maxPasses,
          g);
    }

    /** Sensible defaults keyed off the network's security parameter and the caller's peer set. */
    public static Config forNetwork(
        List<FromGenesisSync.Peer> peers, long networkMagic, long byronSlotsPerEpoch, long k) {
      // Few-peer degradation: never open more than 2 connections per peer (FromGenesisSync's
      // MAX_CONNS_PER_PEER, the A/B optimum), so a 3-relay producer runs ~6 parallel fetches —
      // still
      // a large win over the serial follower via batch verify + pipelined ranges, without abusing a
      // thin peer set. A wider pool caps at 32 fetch slots (plenty for the settled residue).
      int fetchConns = Math.max(1, Math.min(32, peers.size() * 2));
      return new Config(peers, networkMagic, byronSlotsPerEpoch, 1000, fetchConns, k, 8);
    }
  }

  /**
   * The outcome of a catch-up: whether turbo ran, the block height it handed off at, and, when the
   * run ended early or did not start, the reason ({@link SettledCatchUpMetrics.Reason}) or null.
   */
  public record Result(
      boolean ran,
      long snapshotBlockNo,
      long handoffBlockNo,
      long blocksStored,
      String fallbackReason) {
    public Result(boolean ran, long snapshotBlockNo, long handoffBlockNo, long blocksStored) {
      this(ran, snapshotBlockNo, handoffBlockNo, blocksStored, null);
    }
  }

  /** A peer paired with the tip it reported on the last probe (for the fresh-peer filter). */
  private record PeerTip(FromGenesisSync.Peer peer, Tip tip) {}

  private final Config config;

  // The most recent per-peer tip probe. Written by the probe seam on run()'s orchestration thread
  // before each pass starts its threads, and read by the fresh-peer filter there. The store thread
  // also reads it, through confirmBoundary, while a pass runs; it is volatile for that reason.
  private volatile List<PeerTip> lastProbe = List.of();

  // The settled boundary of the current pass, quorum tip block number minus k, written by the probe
  // seam and read by runPass on the same orchestration thread.
  private long quorumBoundary = Long.MIN_VALUE;

  // Why the run ended early, if it did (a SettledCatchUpMetrics.Reason); null while it is fine.
  // Written and read on run()'s orchestration thread only.
  private String endReason;

  // Every probe and every boundary confirmation runs under a deadline on this pool (review R5). The
  // bearer is closed on an overrun, which is what releases the abandoned read.
  private final java.util.concurrent.ExecutorService deadlinePool =
      java.util.concurrent.Executors.newThreadPerTaskExecutor(
          Thread.ofVirtual().name("settled-probe-", 0).factory());

  public TurboResidueCatchUp(Config config) {
    this.config = config;
  }

  /** Release the deadline pool. The engine is not used after this. */
  public void close() {
    deadlinePool.shutdownNow();
  }

  /**
   * Run the settled-residue catch-up, advancing {@code store} from the snapshot point {@code S} to
   * {@code T−k} (the highest settled boundary the peers confirm while turbo runs). Returns a {@link
   * Result} whose {@code handoffBlockNo} is where the live follower should pick up. A missing peer
   * set, an un-discoverable snapshot height, or a sub-unit settled residue is a clean no-op (the
   * follower does the whole gap) — never a failure.
   */
  public Result run(SyncStore store, Point snapshotPoint) {
    endReason = null;
    if (config.peers().isEmpty() || snapshotPoint == null || snapshotPoint.isOrigin()) {
      return new Result(false, 0, 0, 0);
    }
    SnapshotHeight discovered = discoverSnapshotHeight(snapshotPoint);
    if (discovered.disagree()) {
      LOG.log(
          System.Logger.Level.WARNING,
          "[turbo-residue] the peers disagree about the height of the snapshot block ("
              + discovered.answers()
              + "); the settled boundary cannot be trusted, so the stage does not run and the"
              + " follower catches up normally");
      return new Result(
          false, 0, 0, 0, stopOr(SettledCatchUpMetrics.Reason.SNAPSHOT_HEIGHT_MISMATCH));
    }
    OptionalLong sHeight = discovered.height();
    if (sHeight.isEmpty()) {
      LOG.log(
          System.Logger.Level.WARNING,
          "[turbo-residue] could not discover the snapshot height from "
              + Math.max(1, config.guards().minPeers())
              + " peer(s) — the follower will catch up the whole residue serially");
      return new Result(false, 0, 0, 0, stopOr(SettledCatchUpMetrics.Reason.NO_SNAPSHOT_HEIGHT));
    }
    long snapshotBlockNo = sHeight.getAsLong();
    // The height is the peers' word until the first block off S is validated: the store compares.
    store.snapshotHeight(snapshotBlockNo);
    long handoff =
        catchUpLoop(
            snapshotBlockNo,
            config.securityParam(),
            config.unitSize(),
            config.maxPasses(),
            () -> {
              // Probe each peer's tip, remember it per-peer (for the fresh-peer filter below), and
              // hand the loop the tip list it plans the quorum boundary from.
              lastProbe =
                  probeTipsByPeer(
                      config.peers(),
                      config.networkMagic(),
                      config.guards().probeDeadlineMillis(),
                      deadlinePool,
                      () -> config.guards().stopReason().get() != null);
              if (lastProbe.size() < config.guards().minPeers()) {
                // D9: too few distinct peers answered for a majority to mean anything. Plan
                // nothing.
                if (endReason == null) {
                  endReason = stopOr(SettledCatchUpMetrics.Reason.TOO_FEW_PEERS);
                }
                LOG.log(
                    System.Logger.Level.WARNING,
                    "[turbo-residue] only "
                        + lastProbe.size()
                        + " peer(s) answered the tip probe; the stage needs "
                        + config.guards().minPeers()
                        + " — the follower catches up normally");
                return List.<Tip>of();
              }
              List<Tip> tips = lastProbe.stream().map(PeerTip::tip).collect(Collectors.toList());
              // R1: tell the forge gate where the network is before any block of the pass is
              // stored.
              Optional<Tip> quorum = SettledResidueSpan.quorumTip(tips);
              quorum.ifPresent(config.guards().quorumTipSink());
              // The settled boundary of this pass, by block number: the store stores nothing above.
              quorum.ifPresent(
                  t ->
                      quorumBoundary =
                          SettledResidueSpan.settledBoundaryHeight(
                              t.blockNo(), config.securityParam()));
              return tips;
            },
            // Run each pass over ONLY the peers that actually hold the target boundary (#200 Defect
            // 2): a laggard that passed the quorum vote but sits below the boundary would otherwise
            // cap the single header stream at ITS tip, stranding the settled tail. Filtering it out
            // of the pass lets the header + fetch reach the quorum boundary from the fresh peers.
            target -> runPass(store, snapshotBlockNo, target, freshPeersFor(target)));
    long stored = handoff - snapshotBlockNo;
    if (stored <= 0) {
      if (endReason == null) {
        LOG.log(
            System.Logger.Level.INFO,
            "[turbo-residue] the settled residue is below one fetch unit ("
                + config.unitSize()
                + " blocks) — the follower catches up normally");
      }
      return new Result(false, snapshotBlockNo, snapshotBlockNo, 0, endReason);
    }
    LOG.log(
        System.Logger.Level.INFO, doneLine(snapshotBlockNo, handoff, store.storedBlocks(), store));
    return new Result(true, snapshotBlockNo, handoff, stored, endReason);
  }

  /** The one INFO line that ends a successful run. */
  static String doneLine(long snapshotBlockNo, long handoff, long stored, SyncStore store) {
    if (stored == 0) {
      return String.format(
          "[turbo-residue] settled catch-up done: no new block stored (snapshot block %d, the store"
              + " is at block %d) — the follower takes the volatile tail",
          snapshotBlockNo, handoff);
    }
    return String.format(
        "[turbo-residue] settled catch-up done: snapshot block %d → handoff block %d (%d blocks,"
            + " chainLinkViol=%d headerRefused=%d bodyRefused=%d ledgerRefused=%d) — the follower"
            + " takes the volatile tail",
        snapshotBlockNo,
        handoff,
        stored,
        store.chainLinkViolations(),
        store.headerRefusals(),
        store.bodyRefusals(),
        store.ledgerRefusals());
  }

  /** {@code reason}, unless a stop request (shutdown, budget) is the better explanation. */
  private String stopOr(String reason) {
    String stop = config.guards().stopReason().get();
    return stop != null ? stop : reason;
  }

  /**
   * The catch-up control flow (pure over its seams — unit-tested with scripted probe/run fakes):
   * plan the settled span from the peers' tips, run a bulk pass to its boundary, then iterate —
   * re-probe and re-extend while the tip keeps advancing (any newly-settled blocks), so the handoff
   * tracks the CURRENT {@code T−k} (within k of the live tip, #200); hand off when the tip is
   * static (the boundary caught up). Never runs a backward pass (the boundary is monotone) and
   * hands off what a short pass fetched rather than spinning. Bounded by {@code maxPasses} so a
   * fast-racing tip cannot loop forever.
   *
   * @param snapshotBlockNo the block height the store resumes from (S's height)
   * @param k the security parameter (settled/volatile boundary depth, in blocks)
   * @param unitSize the BlockFetch range unit (a residue below this is not worth a parallel pass)
   * @param maxPasses the hard cap on turbo passes
   * @param probeTips fetches the peers' current tips (re-invoked each pass to observe T advancing)
   * @param runToBoundary runs one bulk pass up to the target boundary height, returning the height
   *     it actually reached (== target on success, less if peers fell short)
   * @return the block height to hand off to the serial follower at
   */
  static long catchUpLoop(
      long snapshotBlockNo,
      long k,
      int unitSize,
      int maxPasses,
      Supplier<List<Tip>> probeTips,
      LongUnaryOperator runToBoundary) {
    long boundary = snapshotBlockNo;
    long lastReached = snapshotBlockNo;
    boolean first = true;
    for (int pass = 0; pass < maxPasses; pass++) {
      SettledResidueSpan.Plan plan =
          SettledResidueSpan.plan(snapshotBlockNo, probeTips.get(), k, unitSize, boundary);
      if (first) {
        if (!plan.turbo()) {
          return boundary; // degenerate: no full settled unit at all — the follower does it
        }
        first = false;
      } else if (!SettledResidueSpan.shouldReExtend(lastReached, plan.boundaryBlockNo())) {
        return boundary; // tip static: the settled boundary caught up — hand the volatile tail off
      }
      long reached = runToBoundary.applyAsLong(plan.boundaryBlockNo());
      boundary = SettledResidueSpan.monotoneBoundary(boundary, reached);
      lastReached = reached;
      if (reached < plan.boundaryBlockNo()) {
        return boundary; // a pass fell short (peers did not serve the span) — hand off what we have
      }
    }
    return boundary;
  }

  /**
   * The peers that hold the target boundary — those whose last-probed tip is at or above {@code
   * targetBlockNo}. A pass runs over ONLY these, so a lagging relay (below the boundary) cannot cap
   * the single header stream at its tip and strand the settled tail (#200 Defect 2). Falls back to
   * the whole configured set if the probe is empty or, defensively, if no peer clears the bar (the
   * quorum guarantees a majority do, so the fallback should never be needed).
   */
  List<FromGenesisSync.Peer> freshPeersFor(long targetBlockNo) {
    if (lastProbe.isEmpty()) {
      return config.peers();
    }
    List<FromGenesisSync.Peer> fresh =
        lastProbe.stream()
            .filter(pt -> pt.tip().blockNo() >= targetBlockNo)
            .map(PeerTip::peer)
            .collect(Collectors.toList());
    return fresh.isEmpty() ? config.peers() : fresh;
  }

  /**
   * Run one bulk pass, advancing {@code store} up to {@code targetBlockNo} over {@code passPeers}
   * (the peers that hold the boundary). Reuses the full {@link FromGenesisSync} pipeline bounded to
   * the settled block count (its header stream stops after that many points, so the volatile tail
   * is never enumerated). Returns the block height reached.
   */
  private long runPass(
      SyncStore store,
      long snapshotBlockNo,
      long targetBlockNo,
      List<FromGenesisSync.Peer> passPeers) {
    long current = storeHeight(store, snapshotBlockNo);
    long maxBlocks = passBudget(current, targetBlockNo);
    if (maxBlocks <= 0 || passPeers.isEmpty()) {
      return current;
    }
    String stop = config.guards().stopReason().get();
    if (stop != null) {
      endReason = stop;
      return current;
    }
    store.settledBoundary(quorumBoundary);
    FromGenesisSync sync = newSync(store, passPeers);
    try {
      sync.run(maxBlocks);
    } catch (RuntimeException ended) {
      // An Error on the store thread is wrapped by FromGenesisSync; it is not a fallback. It ends
      // the boot, loudly (review R6).
      for (Throwable c = ended; c != null; c = c.getCause()) {
        if (c instanceof Error error) {
          throw error;
        }
      }
      // A pass that halts (peers stopped serving, a check refused a block before it was stored)
      // hands off what it validated — the follower does the rest. Never propagate: the stage is an
      // optimisation, not a boot dependency. The early end is a WARNING (review R6).
      endReason = reasonOf(ended);
      LOG.log(
          System.Logger.Level.WARNING,
          "[turbo-residue] bulk pass ended early ("
              + endReason
              + "): "
              + ended.getMessage()
              + " — handing off the "
              + store.storedBlocks()
              + " blocks validated so far");
    }
    if (endReason == null && storeHeight(store, snapshotBlockNo) < targetBlockNo) {
      endReason = stopOr(SettledCatchUpMetrics.Reason.SHORT_PASS);
    }
    return storeHeight(store, snapshotBlockNo);
  }

  /**
   * The engine of one pass. The fetch set is exactly {@code passPeers}: the pass never asks
   * PeerSharing for more and never adds harvested ledger relays, so a block producer opens only the
   * connections its operator configured.
   */
  FromGenesisSync newSync(SyncStore store, List<FromGenesisSync.Peer> passPeers) {
    return new FromGenesisSync(
            passPeers,
            config.networkMagic(),
            config.byronSlotsPerEpoch(),
            store,
            config.unitSize(),
            config.fetchConnections())
        .withControl(
            () -> config.guards().stopReason().get() != null, config.guards().probeDeadlineMillis())
        .withClosedPool();
  }

  /**
   * The reason a pass ended: the store's own refusal if it was one, else the stop, else the peers.
   */
  private String reasonOf(RuntimeException ended) {
    for (Throwable c = ended; c != null; c = c.getCause()) {
      if (c instanceof SettledCatchUpStore.Refusal refusal) {
        return refusal.reason();
      }
    }
    return stopOr(SettledCatchUpMetrics.Reason.PEER_ERROR);
  }

  /**
   * A-HIGH-08: the block height the store is actually at — its DURABLE tip height when it can
   * report one, else the snapshot anchor plus what this run stored.
   *
   * <p>The pass budget used {@code snapshotBlockNo + store.storedBlocks()} unconditionally. {@code
   * storedBlocks()} counts only THIS run, so on a <b>restart-resume</b> (residue already stored by
   * an earlier run, this run's counter 0) it evaluated to the snapshot height S while {@link
   * FromGenesisSync} resumes the header stream at the store's tip H — so the pass enumerated {@code
   * target − S} points starting at H and ran {@code H − S} blocks PAST the settled boundary {@code
   * T−k}. That folds reorgable volatile blocks through the settled/turbo path (batch witness
   * verify, no per-header VRF/KES) and seeds the follower's validators with η derived from volatile
   * headers — exactly what turbo is defined never to touch. It also mis-reported the height
   * reached, so the loop concluded the pass fell short and handed off early.
   */
  static long storeHeight(SyncStore store, long snapshotBlockNo) {
    return store.storedTipBlockNo().orElse(snapshotBlockNo + store.storedBlocks());
  }

  /**
   * A-HIGH-08: how many blocks one pass may enumerate — the distance from where the store actually
   * is to the settled boundary, never negative (a store already at/past the boundary asks for
   * nothing).
   */
  static long passBudget(long storeHeight, long targetBlockNo) {
    return Math.max(0L, targetBlockNo - storeHeight);
  }

  /**
   * Probe the peers' current tips (T), <b>keyed by peer</b>. Opens a short-lived ChainSync
   * connection to each configured peer, intersects at origin (which the peer answers with its tip),
   * and collects the (peer, tip) pairs that responded. Peers that fail to connect/handshake are
   * skipped — a thin or partly-dead peer set still yields a quorum tip from whoever answered. The
   * per-peer keying lets the caller both plan the quorum boundary and filter each pass to the peers
   * that hold it (the fresh-peer filter, #200 Defect 2).
   */
  static List<PeerTip> probeTipsByPeer(List<FromGenesisSync.Peer> peers, long networkMagic) {
    java.util.concurrent.ExecutorService pool =
        java.util.concurrent.Executors.newThreadPerTaskExecutor(Thread.ofVirtual().factory());
    try {
      return probeTipsByPeer(peers, networkMagic, Guards.NONE.probeDeadlineMillis(), pool);
    } finally {
      pool.shutdownNow();
    }
  }

  /** As above, each peer's whole probe (connect, handshake, intersect) bounded by a deadline. */
  static List<PeerTip> probeTipsByPeer(
      List<FromGenesisSync.Peer> peers,
      long networkMagic,
      long deadlineMillis,
      java.util.concurrent.ExecutorService pool) {
    return probeTipsByPeer(peers, networkMagic, deadlineMillis, pool, () -> false);
  }

  /**
   * As above, polling {@code stop} before each peer (ZD215): a shutdown or budget stop used to wait
   * out every remaining peer's probe deadline, up to peers x 15 s per pass. The peers probed so
   * far are returned; the caller's stop handling decides what a short list means.
   */
  static List<PeerTip> probeTipsByPeer(
      List<FromGenesisSync.Peer> peers,
      long networkMagic,
      long deadlineMillis,
      java.util.concurrent.ExecutorService pool,
      java.util.function.BooleanSupplier stop) {
    List<PeerTip> tips = new ArrayList<>();
    for (FromGenesisSync.Peer peer : peers.stream().distinct().toList()) {
      if (stop.getAsBoolean()) {
        break;
      }
      try {
        Tip tip =
            withPeer(
                peer,
                networkMagic,
                deadlineMillis,
                pool,
                "tip probe",
                mux -> {
                  ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
                  // Intersecting at origin is always found; the reply carries the peer's tip either
                  // way.
                  ChainSyncMessage m = cs.findIntersect(List.of(Point.ORIGIN));
                  if (m instanceof ChainSyncMessage.IntersectFound f) {
                    return f.tip();
                  } else if (m instanceof ChainSyncMessage.IntersectNotFound nf) {
                    return nf.tip();
                  }
                  return null;
                });
        if (tip != null) {
          tips.add(new PeerTip(peer, tip));
        }
      } catch (RuntimeException skip) {
        // a peer that won't answer a tip probe is simply omitted from the quorum
      }
    }
    return tips;
  }

  /**
   * Run {@code body} on a fresh connection to {@code peer} under one wall-clock deadline for the
   * whole of connect, handshake and body (review R5: {@code findIntersect} has no deadline of its
   * own, and a peer can handshake and never answer). The bearer is closed on every exit, and on an
   * overrun that close is what ends the abandoned read.
   */
  private static <T> T withPeer(
      FromGenesisSync.Peer peer,
      long networkMagic,
      long deadlineMillis,
      java.util.concurrent.ExecutorService pool,
      String what,
      java.util.function.Function<Mux, T> body) {
    java.util.concurrent.atomic.AtomicReference<Mux> opened =
        new java.util.concurrent.atomic.AtomicReference<>();
    java.util.concurrent.atomic.AtomicBoolean abandoned =
        new java.util.concurrent.atomic.AtomicBoolean();
    try {
      return FromGenesisSync.withDeadline(
          pool,
          () -> {
            Mux mux = connect(peer, networkMagic, (int) Math.min(deadlineMillis, 8_000L));
            opened.set(mux);
            if (abandoned.get()) {
              // The deadline passed while the connect was still running: nobody will close this.
              closeQuietly(mux);
            }
            return body.apply(mux);
          },
          deadlineMillis,
          what + " of " + peer);
    } finally {
      abandoned.set(true);
      closeQuietly(opened.get());
    }
  }

  /**
   * The snapshot height as the peers answered it. {@code disagree} is true when two answers differ,
   * in which case there is no height.
   */
  record SnapshotHeight(OptionalLong height, boolean disagree, List<Long> answers) {}

  /**
   * Discover the network block height of the snapshot point S — needed to bound the bulk pass to
   * the settled block count. Intersects at S on a peer (S is a settled point, so any peer holds
   * it), consumes the cursor's RollBackward, and reads the first following header: its {@code
   * block_no} minus one is S's height. If S is already the peer's tip (no following block), S's
   * height is the tip's block number. A peer that holds S but streams nothing after it gives no
   * answer.
   *
   * <p>One peer's reply is not trusted: the engine asks distinct peers until {@link
   * Guards#minPeers()} of them answered (at least one) and the answers must be equal. Two different
   * answers end the stage. The first validated block off S is compared with the answer again by the
   * store ({@link SyncStore#snapshotHeight}).
   */
  SnapshotHeight discoverSnapshotHeight(Point snapshotPoint) {
    int needed = Math.max(1, config.guards().minPeers());
    List<Long> answers = new ArrayList<>();
    for (FromGenesisSync.Peer peer : config.peers().stream().distinct().toList()) {
      if (config.guards().stopReason().get() != null) {
        break;
      }
      try {
        OptionalLong height =
            withPeer(
                peer,
                config.networkMagic(),
                config.guards().probeDeadlineMillis(),
                deadlinePool,
                "snapshot height probe",
                mux -> {
                  ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
                  if (!(cs.findIntersect(List.of(snapshotPoint))
                      instanceof ChainSyncMessage.IntersectFound found)) {
                    return OptionalLong.empty(); // this peer does not hold S — try another
                  }
                  Tip tip = found.tip();
                  if (tip.point().equals(snapshotPoint)) {
                    return OptionalLong.of(tip.blockNo()); // S is the tip — nothing settled
                  }
                  cs.requestNext(); // the cursor's initial RollBackward to S
                  if (cs.requestNext() instanceof ChainSyncMessage.RollForward rf) {
                    long nextHeight =
                        EraHeaderPoint.fromNs8Header(rf.header(), config.byronSlotsPerEpoch())
                            .blockNo();
                    return OptionalLong.of(nextHeight - 1);
                  }
                  return OptionalLong.empty(); // no following block was streamed: no answer
                });
        if (height.isPresent()) {
          answers.add(height.getAsLong());
          if (answers.size() >= needed) {
            break;
          }
        }
      } catch (RuntimeException skip) {
        // try the next peer
      }
    }
    if (answers.isEmpty()) {
      return new SnapshotHeight(OptionalLong.empty(), false, answers);
    }
    boolean disagree = answers.stream().distinct().count() > 1;
    return new SnapshotHeight(
        disagree ? OptionalLong.empty() : OptionalLong.of(answers.get(0)), disagree, answers);
  }

  private static Mux connect(FromGenesisSync.Peer peer, long networkMagic, int timeoutMs) {
    try {
      return PeerConnector.connect(peer.host(), peer.port(), timeoutMs, networkMagic).mux();
    } catch (PeerConnectionException e) {
      throw new IllegalStateException("handshake refused by " + peer + ": " + e.result());
    }
  }

  private static void closeQuietly(Mux mux) {
    if (mux != null) {
      try {
        mux.close();
      } catch (RuntimeException ignored) {
        // closing on the way out
      }
    }
  }

  /**
   * Whether a strict majority of the peers that answered the last tip probe hold the block at
   * {@code boundary} (review R2): one {@code findIntersect} at its (slot, hash) per peer, under the
   * probe deadline. {@code IntersectFound} counts for the peer; a refusal, a failure and a stall do
   * not. The denominator is the number of peers that answered the probe, not the number that answer
   * now, so a peer that goes silent cannot lower the bar.
   */
  public boolean confirmBoundary(Point boundary) {
    List<FromGenesisSync.Peer> probed = lastProbe.stream().map(PeerTip::peer).toList();
    return confirmMajority(
        probed,
        () -> config.guards().stopReason().get() != null,
        peer -> {
          try {
            return withPeer(
                peer,
                config.networkMagic(),
                config.guards().probeDeadlineMillis(),
                deadlinePool,
                "boundary confirmation",
                mux ->
                    new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC))
                            .findIntersect(List.of(boundary))
                        instanceof ChainSyncMessage.IntersectFound);
          } catch (RuntimeException silent) {
            return false; // counts as not held
          }
        });
  }

  /**
   * The majority rule of {@link #confirmBoundary}: {@code holds} is asked of each probed peer in
   * turn, and a strict majority of {@code probed} must say yes. {@code stop} is polled before each
   * dial (ZD102): a shutdown or budget stop answers false at once instead of dialling the rest of
   * the list, each dial costing up to a probe deadline. A stop never confirms.
   */
  static boolean confirmMajority(
      List<FromGenesisSync.Peer> probed,
      java.util.function.BooleanSupplier stop,
      java.util.function.Predicate<FromGenesisSync.Peer> holds) {
    if (probed.isEmpty()) {
      return false;
    }
    int held = 0;
    for (FromGenesisSync.Peer peer : probed) {
      if (stop.getAsBoolean()) {
        return false;
      }
      if (holds.test(peer)) {
        held++;
      }
      if (held * 2 > probed.size()) {
        return true;
      }
    }
    return held * 2 > probed.size();
  }

  /** The peer set this catch-up will use (for logging / callers). */
  public Optional<List<FromGenesisSync.Peer>> peers() {
    return config.peers().isEmpty() ? Optional.empty() : Optional.of(config.peers());
  }
}
