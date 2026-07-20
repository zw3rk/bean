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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.localclient.SnapshotUtxoLsm;
import com.zw3rk.bean.node.localclient.UtxoBlockDiff;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Optional;

/**
 * The L2.3 A1 follow-path bridge (ADR-0023): a {@link BlockSink} that drives a {@link MultiForkUtxo}
 * (one {@link LedgerHandle} per candidate chain over the shared settled backing) and publishes the
 * selected fork to the live N2C query view via {@link SnapshotUtxoLsm#adoptHandle}.
 *
 * <p><b>Why a sink, not bespoke follow-loop wiring.</b> The {@link ReorgCoordinator} already drives
 * the whole consistent reorg sequence — {@code switchToFork} → {@code sink.rollbackTo(ancestor)} →
 * per-block {@code sink.applyBlock(...)}, with the σ-drift-#35 mid-branch failure rollback that rolls
 * <em>both</em> the chain and every sink back. Wrapping the multi-fork ledger in a sink means that
 * exact orchestration drives the volatile UTxO window for free, preserving the #35 invariant
 * mechanically rather than re-implementing the reorg mirror in the 1206-line, concurrency-critical
 * {@link MultiPeerFollower}. On the selected (winning) chain this is byte-identical to the prior
 * {@link SnapshotUtxoLsm}-in-the-composite-sink behaviour: a forward block prepends one layer to the
 * selected fork; a rollback drops layers (no value-undo); both publish the selected fork as the
 * live view.
 *
 * <p><b>Single-chain mode (A1).</b> The sink tracks one fork — {@code mainId} — exactly mirroring
 * the chain the {@link ReorgCoordinator} commits. The eager all-candidate fork set (A2/A3) lives in
 * the follower, which owns the same {@link MultiForkUtxo} and adopts the winner with an O(1) switch;
 * this sink only ever extends/rolls-back/publishes the <em>selected</em> fork, so the two layers do
 * not race for the fork set (the follower's selection runs under its own monitor).
 *
 * <p><b>Threading.</b> {@link ReorgCoordinator#reorg} is {@code synchronized}, and the single-peer
 * {@link NodeFollower} applies serially, so the sink's mutations (apply/rollback) are externally
 * serialized exactly as {@link SnapshotUtxoLsm}'s {@code synchronized} apply/rollback were. Each
 * {@code adoptHandle} publishes an <em>immutable</em> {@link LedgerHandle}, so N2C query threads read
 * a consistent snapshot with no extra lock. The sink itself adds no shared mutable state beyond the
 * (single-writer) {@link MultiForkUtxo} and the applied-point bookkeeping.
 */
public final class MultiForkUtxoSink implements BlockSink {

  /** Settle the volatile window's prefix into the shared backing this often (in applied blocks). */
  private static final int FOLD_EVERY = 500;

  private final MultiForkUtxo forks;
  private final Object mainId;
  private final SnapshotUtxoLsm snapshotUtxo; // the live query view; adoptHandle publishes the fork
  private final int maxHistory; // keep this many volatile blocks before settling the prefix (≈k)
  private final int foldEvery;

  /** The points of the volatile blocks on the selected fork, oldest→newest (kept 1:1 with layers). */
  private final Deque<LedgerPoint> volatilePoints = new ArrayDeque<>();

  /** The chain point the selected fork is current at — the live applied point. */
  private volatile LedgerPoint currentPoint;

  /** The highest point folded into the shared backing (the durable settled point of this fork). */
  private volatile LedgerPoint settledPoint;

  private int sinceFold;

  /**
   * @param forks the multi-fork ledger, rooted on {@code snapshotUtxo.settledBacking()} at {@code
   *     mainId} — the follower (A2/A3) shares this same instance for the all-candidate fork set.
   * @param mainId the selected/main fork id this sink extends in lock-step with the chain store.
   * @param snapshotUtxo the live N2C query view; its selected-fork handle is republished here.
   * @param basePoint the snapshot/genesis anchor the volatile window extends (may be {@code null}).
   * @param maxHistory keep this many volatile blocks before folding the prefix (the rollback window
   *     k; matching {@link SnapshotUtxoLsm}'s bound so the volatile chain stays bounded).
   * @param foldEvery applied blocks between settled-prefix folds (the flush cadence).
   */
  public MultiForkUtxoSink(
      MultiForkUtxo forks,
      Object mainId,
      SnapshotUtxoLsm snapshotUtxo,
      LedgerPoint basePoint,
      int maxHistory,
      int foldEvery) {
    this.forks = forks;
    this.mainId = mainId;
    this.snapshotUtxo = snapshotUtxo;
    this.maxHistory = maxHistory;
    this.foldEvery = foldEvery;
    this.currentPoint = basePoint;
    this.settledPoint = basePoint;
    forks.adopt(mainId);
    // Publish the (empty) base view so the live query view starts consistent with this sink.
    if (snapshotUtxo != null) {
      snapshotUtxo.adoptHandle(forks.selected());
    }
  }

  /** Production cadence (k = 2160, fold every 500 applied blocks), matching {@link SnapshotUtxoLsm}. */
  public MultiForkUtxoSink(
      MultiForkUtxo forks, Object mainId, SnapshotUtxoLsm snapshotUtxo, LedgerPoint basePoint) {
    this(forks, mainId, snapshotUtxo, basePoint, 2160, FOLD_EVERY);
  }

  @Override
  public synchronized void applyBlock(LedgerPoint point, byte[] rawBlock) {
    applyForward(point, rawBlock, java.util.List.of());
  }

  /**
   * B3.4b (lode/plan/leios-block-adoption-milestone.md): apply a rolled-forward RB together with the
   * transaction bodies of the Endorser Block(s) it anchors, so an EB-carried spend is folded into
   * the selected fork's UTxO — not just the RB's own txs. Without this the multi-peer producer's
   * UTxO is incomplete on a Leios net and forges double-spends.
   */
  @Override
  public synchronized void applyBlock(
      LedgerPoint point, byte[] rawBlock, java.util.List<byte[]> endorserBlockTxBodies) {
    applyForward(point, rawBlock, endorserBlockTxBodies);
  }

  private void applyForward(LedgerPoint point, byte[] rawBlock, java.util.List<byte[]> ebTxBodies) {
    applyForwardDiff(point, diffOf(rawBlock, ebTxBodies));
  }

  /**
   * Fast-restart parallel-replay seam (part 3): apply a block whose UTxO forward diff was precomputed
   * off the fold thread. Byte-identical to {@link #applyForward} — same idempotency guard, same {@code
   * forks.apply}, same fold cadence + publish — only the pure decode+hash of the diff was lifted off
   * this thread. Package-visible; {@link #applyDecoded} drives it.
   */
  synchronized void applyForwardDiff(LedgerPoint point, Map<UtxoKey, UtxoLookup> diff) {
    // Idempotent per point: ignore a block at or before the point we've already applied. Mirrors
    // SnapshotUtxoLsm#apply so the follow path's catch-up↔live overlap / batch re-fetch (which
    // re-delivers blocks) never double-applies a diff to the selected fork.
    LedgerPoint at = currentPoint;
    if (at != null && point.slot() <= at.slot()) {
      return;
    }
    if (diff == null) {
      return; // pre-Conway / unknown era — nothing to apply (matches SnapshotUtxoLsm)
    }
    forks.apply(mainId, diff, point.slot());
    volatilePoints.addLast(point);
    currentPoint = point;
    if (snapshotUtxo != null) {
      snapshotUtxo.setLivePoint(point); // keep the live view's applied point + #75 health current
    }
    // Settle the prefix that has fallen ≥maxHistory deep on the fold cadence, keeping the volatile
    // chain bounded. Folds only the SELECTED fork's prefix; the follower's all-candidate settle
    // (A3, minCommonSettledSlot) is the path that bounds memory across multiple live forks.
    if (++sinceFold >= foldEvery && volatilePoints.size() > maxHistory) {
      LedgerPoint settleUpTo = null;
      for (int i = volatilePoints.size() - maxHistory; i > 0; i--) {
        settleUpTo = volatilePoints.removeFirst(); // now ≥ maxHistory deep — settle it
      }
      forks.foldThrough(settleUpTo.slot()); // settles the prefix into the shared overlay runs
      settledPoint = settleUpTo;
      // Persist the durable resume point + compact, but only when this fold actually advanced the
      // flushed frontier to settleUpTo (its slot == highestFlushedSlot — the reload consistency
      // condition). Option C's persistUpTo can leave the frontier AHEAD of settledPoint after an
      // ahead-runs realign; a fold below it must not write a below-frontier (inconsistent)
      // checkpoint that would self-heal to genesis on the next restart. In normal operation
      // settleUpTo is always above the frontier, so this always checkpoints (behaviour-preserving).
      if (snapshotUtxo != null && settleUpTo.slot() == snapshotUtxo.highestFlushedSlot()) {
        snapshotUtxo.checkpointResume(settleUpTo, false);
      }
      sinceFold = 0;
    }
    publish();
  }

  /**
   * Fast-restart parallel-replay seam (part 3): apply a block whose UTxO forward diff was precomputed
   * off the fold thread. A {@code decoded} carrier applies its precomputed diff directly (byte-identical
   * to {@link #applyForward}); a {@code !decoded} carrier re-decodes via {@link #applyBlock}, exactly as
   * the serial path would. Only ever driven on the single boot-replay thread, before the follow starts.
   */
  @Override
  public synchronized void applyDecoded(PreDecodedBlock pre) {
    if (!pre.decoded()) {
      applyBlock(pre.point(), pre.rawBlock(), pre.endorserBlockTxBodies());
      return;
    }
    applyForwardDiff(pre.point(), pre.utxoDiff());
  }

  @Override
  public synchronized void rollbackTo(LedgerPoint point) {
    // Drop the layers above the target on the selected fork — a chain walk, no value-undo (mirrors
    // SnapshotUtxoLsm#rollbackTo). A reorg deeper than our volatile window is never honest Praos; the
    // ChainDb is the authority there, so we still truncate (truncateTo below the bottom layer yields
    // the bare base, reading straight from the settled backing).
    LedgerHandle truncated = forks.handle(mainId).truncateTo(point.slot());
    forks.replace(mainId, truncated);
    while (!volatilePoints.isEmpty() && !volatilePoints.peekLast().equals(point)) {
      volatilePoints.removeLast();
    }
    currentPoint = point;
    if (snapshotUtxo != null) {
      snapshotUtxo.setLivePoint(point);
    }
    publish();
  }

  @Override
  public Optional<LedgerPoint> appliedPoint() {
    return Optional.ofNullable(currentPoint);
  }

  @Override
  public synchronized boolean realignTo(LedgerPoint resumePoint) {
    // Mirror SnapshotUtxoLsm#realignTo: rewind the applied point BACKWARD only, so a re-followed
    // window is re-applied rather than skipped by the idempotency guard. Never advance forward.
    LedgerPoint at = currentPoint;
    if (resumePoint == null || at == null || resumePoint.slot() >= at.slot()) {
      return false;
    }
    LedgerHandle truncated = forks.handle(mainId).truncateTo(resumePoint.slot());
    forks.replace(mainId, truncated);
    while (!volatilePoints.isEmpty() && volatilePoints.peekLast().slot() > resumePoint.slot()) {
      volatilePoints.removeLast();
    }
    currentPoint = resumePoint;
    if (settledPoint != null && settledPoint.slot() > resumePoint.slot()) {
      settledPoint = resumePoint;
    }
    if (snapshotUtxo != null) {
      snapshotUtxo.setLivePoint(resumePoint);
    }
    publish();
    return true;
  }

  /**
   * Checkpoint the durable resume point on shutdown (mirrors {@link SnapshotUtxoLsm#persist}): fold
   * the whole volatile window of the selected fork into the overlay runs, then flush + compact +
   * checkpoint so the next start resumes from the live tip. The follower (A2/A3) prunes the loser
   * forks first; only the selected fork is settled here.
   */
  public synchronized void persist() {
    if (currentPoint == null || snapshotUtxo == null) {
      return;
    }
    // settleTo clamps to minCommonSettledSlot, so a still-live loser fork (not yet pruned) is never
    // corrupted; with only the selected fork live the whole window settles. Flush + checkpoint at
    // the live tip so the next start resumes from there.
    forks.settleTo(currentPoint.slot());
    volatilePoints.clear();
    settledPoint = currentPoint;
    snapshotUtxo.checkpointResume(currentPoint, true);
    publish();
  }

  /**
   * <b>Bounded checkpoint (Option C).</b> Fold + checkpoint the selected fork only up to {@code
   * durableSlot} — the chain store's DURABLE (immutable) tip — instead of the live tip {@link
   * #persist} uses. Because the {@link com.zw3rk.bean.storage.ChainDb} keeps its most recent
   * {@code k} blocks in an in-memory volatile fragment that a non-clean restart loses, its durable
   * tip is structurally {@code live_tip − k}; checkpointing the overlay at the live tip (as {@link
   * #persist} did on the 60s cadence, #83) left the durable checkpoint ~k blocks AHEAD of the chain
   * store, forcing a deep {@code REALIGN_TO_TIP} over the {@code (tip, checkpoint]} window on every
   * restart (the #131 realign trigger). Bounding the checkpoint to the durable tip keeps it at/below
   * the recoverable chain tip, so the startup reconciliation {@code RESUME}s instead.
   *
   * <p>Folds only the settled (≥k-deep) common prefix at or below a REAL on-chain volatile point ≤
   * {@code durableSlot}, and only when it advances the flushed frontier — so the checkpoint slot
   * always equals {@link SnapshotUtxoLsm#highestFlushedSlot()} (the reload consistency guard holds)
   * and never exceeds {@code durableSlot}. Mirrors the inline fold cadence in {@link #applyForward}
   * ({@code foldThrough} at a real point, then {@code checkpointResume(point, false)}), differing
   * only in the timer trigger and the durable-tip bound. Folding nothing leaves the last consistent
   * checkpoint untouched.
   *
   * @param durableSlot the chain store's durable (immutable) tip slot, or {@link Long#MIN_VALUE} for
   *     "no durable tip yet" (a no-op).
   */
  public synchronized void persistUpTo(long durableSlot) {
    if (currentPoint == null || snapshotUtxo == null) {
      return;
    }
    long bound = Math.min(currentPoint.slot(), durableSlot);
    LedgerPoint target = highestVolatileAtOrBelow(bound);
    if (target == null || target.slot() <= snapshotUtxo.highestFlushedSlot()) {
      return; // nothing new to durably settle at or below the chain store's durable tip
    }
    forks.foldThrough(target.slot()); // settle the ≥k-deep prefix into the shared overlay runs
    while (!volatilePoints.isEmpty() && volatilePoints.peekFirst().slot() <= target.slot()) {
      volatilePoints.removeFirst();
    }
    settledPoint = target;
    // The runs were just flushed by foldThrough to target.slot(); persist the durable resume point +
    // compact (checkpoint slot == highestFlushedSlot, so the reload consistency guard holds).
    snapshotUtxo.checkpointResume(target, false);
    publish();
  }

  /**
   * The newest volatile point on the selected fork whose slot is at or below {@code slot}, or {@code
   * null} if none is that low. {@link #volatilePoints} is ordered oldest→newest, so the last point at
   * or below the bound is the highest — the safe settle target for {@link #persistUpTo}.
   */
  private LedgerPoint highestVolatileAtOrBelow(long slot) {
    LedgerPoint found = null;
    for (LedgerPoint p : volatilePoints) { // oldest → newest
      if (p.slot() <= slot) {
        found = p;
      } else {
        break;
      }
    }
    return found;
  }

  /** The selected fork's current handle (the live view this sink publishes). */
  public LedgerHandle selectedHandle() {
    return forks.selected();
  }

  /** The multi-fork ledger this sink drives (shared with the follower for A2/A3). */
  public MultiForkUtxo forks() {
    return forks;
  }

  /** Publish the selected fork as the live N2C query view — an O(1) handle swap. */
  private void publish() {
    if (snapshotUtxo != null) {
      snapshotUtxo.adoptHandle(forks.selected());
    }
  }

  /**
   * The forward UTxO diff of a raw block, or {@code null} for a pre-Conway / unknown era. Mirrors
   * {@link SnapshotUtxoLsm#applyBlock}'s era handling exactly: a Conway block folds its whole body;
   * a Dijkstra arm-8 ranking block folds its Conway-shaped transactions — the legacy segregated
   * first four segments, or the CIP-176 non-segregated body (task #184) via {@link ConwayShapedBody}.
   */
  private static Map<UtxoKey, UtxoLookup> diffOf(byte[] rawBlock, java.util.List<byte[]> ebTxBodies) {
    BlockView block = BlockView.decode(rawBlock);
    if (block.isConway() || block.isDijkstra()) {
      return UtxoBlockDiff.of(ConwayShapedBody.of(block), ebTxBodies);
    }
    return null;
  }
}
