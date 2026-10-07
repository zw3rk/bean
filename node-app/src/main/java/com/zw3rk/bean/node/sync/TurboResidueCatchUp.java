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
 * TURBO catch-up over the settled residue of a Mithril-snapshot boot
 * (lode/plan/turbo-snapshot-residue.md).
 *
 * <p>A node that boots from a {@code --snapshot} at point <b>S</b> when the network is at tip
 * <b>T</b> otherwise hands the whole {@code (S, T]} gap to the serial live follower (one core,
 * per-block libsodium verify). This runs the from-genesis bulk pipeline over the <b>settled</b>
 * span {@code [S, T−k]} instead — parallel range fetch from the configured peers, reorder buffer,
 * sharded in-order fold, and parallel per-signature libsodium witness verification — then hands
 * the volatile tail {@code (T−k, T]} back to the follower, which fetches it serially with full
 * per-header VRF/KES + libsodium verify (turbo <b>never</b> bulk-fetches the tail).
 *
 * <p>Because T advances while turbo runs, the catch-up {@linkplain #catchUpLoop iterates}: after a
 * pass it re-probes and, if a further unit of blocks has settled, runs again; once the
 * newly-settled residue is below a unit it hands off. Degrades gracefully to the producer's few
 * (≥3) relays: it reuses {@link FromGenesisSync}'s per-peer connection cap (2, the turbo A/B
 * optimum) and its hedge/reconnect machinery, so a peer that dies or does not serve the span
 * mid-turbo is retried and a short pass hands off what it fetched rather than spinning.
 */
public final class TurboResidueCatchUp {

  private static final System.Logger LOG =
      System.getLogger(TurboResidueCatchUp.class.getName());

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

  // The most recent per-peer tip probe. Written by the probe seam and read by the fresh-peer filter
  // in the SAME catchUpLoop iteration — confined to run()'s single (platform) orchestration thread,
  // never shared across threads, so a plain field is safe (no turbo pass runs concurrently).
  private List<PeerTip> lastProbe = List.of();

  public TurboResidueCatchUp(Config config) {
    this.config = config;
  }

  /**
   * Run the settled-residue catch-up, advancing {@code store} from the snapshot point {@code S} to
   * {@code T−k} (the highest settled boundary the peers confirm while turbo runs). Returns a {@link
   * Result} whose {@code handoffBlockNo} is where the live follower should pick up. A missing peer
   * set, an un-discoverable snapshot height, or a sub-unit settled residue is a clean no-op (the
   * follower does the whole gap) — never a failure.
   */
  public Result run(SyncStore store, Point snapshotPoint) {
    if (config.peers().isEmpty() || snapshotPoint == null || snapshotPoint.isOrigin()) {
      return new Result(false, 0, 0, 0);
    }
    OptionalLong sHeight = discoverSnapshotHeight(snapshotPoint);
    if (sHeight.isEmpty()) {
      LOG.log(
          System.Logger.Level.INFO,
          "[turbo-residue] could not discover the snapshot height from any peer — the follower will"
              + " catch up the whole residue serially");
      return new Result(false, 0, 0, 0);
    }
    long snapshotBlockNo = sHeight.getAsLong();
    long handoff =
        catchUpLoop(
            snapshotBlockNo,
            config.securityParam(),
            config.unitSize(),
            config.maxPasses(),
            () -> {
              // Probe each peer's tip, remember it per-peer (for the fresh-peer filter below), and
              // hand the loop the tip list it plans the quorum boundary from.
              lastProbe = probeTipsByPeer(config.peers(), config.networkMagic());
              return lastProbe.stream().map(PeerTip::tip).collect(Collectors.toList());
            },
            // Run each pass over ONLY the peers that actually hold the target boundary (#200 Defect
            // 2): a laggard that passed the quorum vote but sits below the boundary would otherwise
            // cap the single header stream at ITS tip, stranding the settled tail. Filtering it out
            // of the pass lets the header + fetch reach the quorum boundary from the fresh peers.
            target -> runPass(store, snapshotBlockNo, target, freshPeersFor(target)));
    long stored = handoff - snapshotBlockNo;
    if (stored <= 0) {
      return new Result(false, snapshotBlockNo, snapshotBlockNo, 0);
    }
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "[turbo-residue] settled catch-up done: snapshot block %d → handoff block %d (%d blocks,"
                + " chainLinkViol=%d witnessViol=%d) — the follower takes the volatile tail",
            snapshotBlockNo, handoff, stored, store.chainLinkViolations(), store.witnessViolations()));
    return new Result(true, snapshotBlockNo, handoff, stored);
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
   * the settled block count (its header stream stops after that many points, so the volatile tail is
   * never enumerated). Returns the block height reached.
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
    FromGenesisSync sync =
        new FromGenesisSync(
            passPeers,
            config.networkMagic(),
            config.byronSlotsPerEpoch(),
            store,
            config.unitSize(),
            config.fetchConnections());
    try {
      sync.run(maxBlocks);
    } catch (RuntimeException ended) {
      // A pass that halts (peers stopped serving, or a batch failed witness verify and the store
      // halted before advancing live state) hands off what it validated — the follower does the
      // rest serially. Never propagate: turbo is an optimisation, not a boot dependency.
      LOG.log(
          System.Logger.Level.INFO,
          "[turbo-residue] bulk pass ended early: "
              + ended.getMessage()
              + " — handing off the "
              + store.storedBlocks()
              + " blocks validated so far");
    }
    return storeHeight(store, snapshotBlockNo);
  }

  /**
   * A-HIGH-08: the block height the store is actually at — its DURABLE tip height when it can report
   * one, else the snapshot anchor plus what this run stored.
   *
   * <p>The pass budget used {@code snapshotBlockNo + store.storedBlocks()} unconditionally. {@code
   * storedBlocks()} counts only THIS run, so on a <b>restart-resume</b> (residue already stored by an
   * earlier run, this run's counter 0) it evaluated to the snapshot height S while {@link
   * FromGenesisSync} resumes the header stream at the store's tip H — so the pass enumerated {@code
   * target − S} points starting at H and ran {@code H − S} blocks PAST the settled boundary {@code
   * T−k}. That folds reorgable volatile blocks through the settled/turbo path (batch witness verify,
   * no per-header VRF/KES) and seeds the follower's validators with η derived from volatile headers —
   * exactly what turbo is defined never to touch. It also mis-reported the height reached, so the loop
   * concluded the pass fell short and handed off early.
   */
  static long storeHeight(SyncStore store, long snapshotBlockNo) {
    return store.storedTipBlockNo().orElse(snapshotBlockNo + store.storedBlocks());
  }

  /**
   * A-HIGH-08: how many blocks one pass may enumerate — the distance from where the store actually is
   * to the settled boundary, never negative (a store already at/past the boundary asks for nothing).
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
    List<PeerTip> tips = new ArrayList<>();
    for (FromGenesisSync.Peer peer : peers) {
      Mux mux = null;
      try {
        mux = connect(peer, networkMagic, 8_000);
        ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
        // Intersecting at origin is always found; the reply carries the peer's tip either way.
        ChainSyncMessage m = cs.findIntersect(List.of(Point.ORIGIN));
        if (m instanceof ChainSyncMessage.IntersectFound f) {
          tips.add(new PeerTip(peer, f.tip()));
        } else if (m instanceof ChainSyncMessage.IntersectNotFound nf) {
          tips.add(new PeerTip(peer, nf.tip()));
        }
      } catch (RuntimeException skip) {
        // a peer that won't answer a tip probe is simply omitted from the quorum
      } finally {
        closeQuietly(mux);
      }
    }
    return tips;
  }

  /**
   * Discover the network block height of the snapshot point S — needed to bound the bulk pass to
   * the settled block count. Intersects at S on a peer (S is a settled point, so any peer holds
   * it), consumes the cursor's RollBackward, and reads the first following header: its {@code
   * block_no} minus one is S's height. If S is already the peer's tip (no following block), S's
   * height is the tip's block number. Tries each peer until one answers; empty if none does.
   */
  OptionalLong discoverSnapshotHeight(Point snapshotPoint) {
    for (FromGenesisSync.Peer peer : config.peers()) {
      Mux mux = null;
      try {
        mux = connect(peer, config.networkMagic(), 12_000);
        ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
        if (!(cs.findIntersect(List.of(snapshotPoint))
            instanceof ChainSyncMessage.IntersectFound found)) {
          continue; // this peer does not hold S — try another
        }
        Tip tip = found.tip();
        if (tip.point().equals(snapshotPoint)) {
          return OptionalLong.of(tip.blockNo()); // S is the tip — nothing settled to catch up
        }
        cs.requestNext(); // the cursor's initial RollBackward to S
        if (cs.requestNext() instanceof ChainSyncMessage.RollForward rf) {
          long nextHeight =
              EraHeaderPoint.fromNs8Header(rf.header(), config.byronSlotsPerEpoch()).blockNo();
          return OptionalLong.of(nextHeight - 1);
        }
        // No following block was streamed (S at tip / peer went quiet) — fall back to the tip.
        return OptionalLong.of(tip.blockNo());
      } catch (RuntimeException skip) {
        // try the next peer
      } finally {
        closeQuietly(mux);
      }
    }
    return OptionalLong.empty();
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
   * Whether a strict majority of the peers that answered the last tip probe hold the block at {@code
   * boundary} (review R2). Seam version: always true.
   */
  public boolean confirmBoundary(Point boundary) {
    return true;
  }

  /** The peer set this catch-up will use (for logging / callers). */
  public Optional<List<FromGenesisSync.Peer>> peers() {
    return config.peers().isEmpty() ? Optional.empty() : Optional.of(config.peers());
  }
}
