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
package com.zw3rk.bean.consensus.utxo;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * The L2.3 A1 follow-path bridge (ADR-0023): a {@link BlockSink} that drives a {@link
 * MultiForkUtxo} (one {@link LedgerHandle} per candidate chain over the shared settled backing) and
 * publishes the selected fork to the live N2C query view via {@link SnapshotUtxoLsm#adoptHandle}.
 *
 * <p><b>Why a sink, not bespoke follow-loop wiring.</b> The {@link ReorgCoordinator} already drives
 * the whole consistent reorg sequence — {@code switchToFork} → {@code sink.rollbackTo(ancestor)} →
 * per-block {@code sink.applyBlock(...)}, with the σ-drift-#35 mid-branch failure rollback that
 * rolls <em>both</em> the chain and every sink back. Wrapping the multi-fork ledger in a sink means
 * that exact orchestration drives the volatile UTxO window for free, preserving the #35 invariant
 * mechanically rather than re-implementing the reorg mirror in the 1206-line, concurrency-critical
 * {@link MultiPeerFollower}. On the selected (winning) chain this is byte-identical to the prior
 * {@link SnapshotUtxoLsm}-in-the-composite-sink behaviour: a forward block prepends one layer to
 * the selected fork; a rollback drops layers (no value-undo); both publish the selected fork as the
 * live view.
 *
 * <p><b>Fold contract (durable-tip-bounded, never depth-triggered).</b> A block is settled into the
 * shared overlay runs <em>only</em> by {@link #persistUpTo(long)}, bounded by the ChainDb's DURABLE
 * (immutable) tip. This sink runs <b>no</b> inline, depth-triggered fold: because a rollback only
 * truncates volatile layers and can never undo a settled run, folding a block that a later deep
 * re-anchor rolls back below would leave orphaned creates/spends permanently in the runs (a funded
 * UTxO silently reads 0 — RCA: {@code lode/research/storage/utxo-reorg-view-corruption.md}). The
 * durable tip is only ever advanced by committed history, so an un-committed (private/orphaned)
 * fork's blocks are never folded and a deep re-anchor's {@code truncateTo} fully reverts them. The
 * durable tip lags the live tip by ~k, so the volatile window persistUpTo folds away stays bounded.
 *
 * <p><b>Window bound (VERIFY-refold OOM, 2026-11-13).</b> That bound holds only while something
 * calls {@link #persistUpTo(long)}. Its one periodic caller, the 60 s {@code overlay-checkpoint}
 * task, runs the settled σ+gov checkpointer pass on the same thread right after, and a pass over a
 * long settled residue takes minutes. A boot replay applies hundreds of blocks a second, all at or
 * below the durable tip, so the layers grew with the span: a mainnet VERIFY second boot held 88,983
 * layers (11.8 M UTxO keys) at -Xmx12g and died of heap exhaustion. Given a durable-tip supplier,
 * the sink therefore makes the same {@code persistUpTo(durableTip)} call from the apply path once
 * the window holds {@code 2 × maxHistory} layers. It folds exactly what the periodic call would
 * fold — never above the durable tip — so the fold contract above is unchanged. At the live tip the
 * window is about k layers, so the bound never triggers there.
 *
 * <p><b>Single-chain mode (A1).</b> The sink tracks one fork — {@code mainId} — exactly mirroring
 * the chain the {@link ReorgCoordinator} commits. The eager all-candidate fork set (A2/A3) lives in
 * the follower, which owns the same {@link MultiForkUtxo} and adopts the winner with an O(1)
 * switch; this sink only ever extends/rolls-back/publishes the <em>selected</em> fork, so the two
 * layers do not race for the fork set (the follower's selection runs under its own monitor).
 *
 * <p><b>Threading.</b> {@link ReorgCoordinator#reorg} is {@code synchronized}, and the single-peer
 * {@link NodeFollower} applies serially, so the sink's mutations (apply/rollback) are externally
 * serialized exactly as {@link SnapshotUtxoLsm}'s {@code synchronized} apply/rollback were. Each
 * {@code adoptHandle} publishes an <em>immutable</em> {@link LedgerHandle}, so N2C query threads
 * read a consistent snapshot with no extra lock. The sink itself adds no shared mutable state
 * beyond the (single-writer) {@link MultiForkUtxo} and the applied-point bookkeeping.
 */
public final class MultiForkUtxoSink implements BlockSink, UtxoPinSource {

  private static final System.Logger LOG = System.getLogger(MultiForkUtxoSink.class.getName());

  /**
   * The default {@code foldEvery} value the 4-arg constructor passes for call-site parity with
   * {@link SnapshotUtxoLsm}; this sink no longer runs a depth-triggered inline fold (folding is
   * delegated to {@link #persistUpTo(long)}), so it does not drive any fold cadence here.
   */
  private static final int FOLD_EVERY = 500;

  private final MultiForkUtxo forks;
  private final Object mainId;
  private final SnapshotUtxoLsm snapshotUtxo; // the live query view; adoptHandle publishes the fork

  /**
   * The points of the volatile blocks on the selected fork, oldest→newest (kept 1:1 with layers).
   */
  private final Deque<LedgerPoint> volatilePoints = new ArrayDeque<>();

  /**
   * AD15: the hash-exact chain of the selected fork - settled AND volatile, oldest to newest,
   * bounded to {@link SnapshotUtxoLsm#MAX_LINEAGE_POINTS} - persisted beside each checkpoint so a
   * restart can PROVE that the chain-store tip lies on the overlay's chain. Maintained in step with
   * {@link #volatilePoints}: appended on each applied block, cut on {@link #rollbackTo}/{@link
   * #realignTo}; seeded at construction from the lineage recovered with the checkpoint.
   */
  private final Deque<LedgerPoint> lineage = new ArrayDeque<>();

  /**
   * Hash-exact immutable handles for the volatile points. A slot alone is not a chain point: two
   * competing blocks may legally occupy the same slot, and truncating the selected tip by slot can
   * therefore return a descendant or a handle from the wrong fork. Candidate validation consumes
   * only {@link #handleAt(LedgerPoint)} and fails closed when the exact point is unavailable.
   */
  private final Deque<HandleCheckpoint> volatileHandles = new ArrayDeque<>();

  private record HandleCheckpoint(LedgerPoint point, LedgerHandle handle) {}

  /**
   * ZD61: the hash of every block this sink applied on the selected fork since the settled point
   * (slot to point), including blocks that carry no diff. While {@link #currentHandleExact} holds
   * the layers of the selected fork are exactly these blocks, so the slot-truncated handle at a
   * recorded point is hash-exact even when no handle was retained for it. Cleared of everything
   * above a rollback target and of everything below the settled point; never written while the flag
   * is false (the layers are then not known to belong to the recorded chain).
   */
  private final java.util.TreeMap<Long, LedgerPoint> recorded = new java.util.TreeMap<>();

  /** The chain point the selected fork is current at — the live applied point. */
  private volatile LedgerPoint currentPoint;

  /** Whether {@link #currentPoint}'s hash-exact handle is known, not merely slot-truncated. */
  private boolean currentHandleExact = true;

  /** The highest point folded into the shared backing (the durable settled point of this fork). */
  private volatile LedgerPoint settledPoint;

  private volatile LedgerHandle settledHandle;

  /**
   * The chain store's durable (immutable) tip slot, the same bound the periodic caller passes to
   * {@link #persistUpTo(long)}; {@code null} turns the window bound off (no fold from the apply
   * path).
   */
  private final LongSupplier durableTip;

  /** The volatile-window size at which the apply path folds: {@code 2 × maxHistory}. */
  private final int maxVolatileBlocks;

  /**
   * HC21 F3 / R3-1: the slot of the past-point window's anchor, which a settle never passes, so the
   * anchor keeps its handle; {@code null} (the default, past points off) leaves the settle bounded
   * by the durable tip alone, as before HC21. See {@link #retainPastPointWindow}.
   */
  private LongSupplier pastPointAnchorSlot;

  /** HC21 Origin: the point this sink was built at (the snapshot point, or genesis). */
  private final LedgerPoint basePoint;

  /**
   * The window size at which the apply path next tries a fold. Raised past {@link
   * #maxVolatileBlocks} when a try could not fold (the durable tip lags), so the window is not
   * rescanned on every block.
   */
  private int nextBoundCheckAt;

  /**
   * @param forks the multi-fork ledger, rooted on {@code snapshotUtxo.settledBacking()} at {@code
   *     mainId} — the follower (A2/A3) shares this same instance for the all-candidate fork set.
   * @param mainId the selected/main fork id this sink extends in lock-step with the chain store.
   * @param snapshotUtxo the live N2C query view; its selected-fork handle is republished here.
   * @param basePoint the snapshot/genesis anchor the volatile window extends (may be {@code null}).
   * @param maxHistory the security parameter k. With a {@code durableTip} it sets the window bound
   *     ({@code 2 × maxHistory} layers, see the class Javadoc); without one it is unused. It never
   *     drives a depth-triggered fold: every fold goes through {@link #persistUpTo(long)}, bounded
   *     by the ChainDb's durable tip.
   * @param foldEvery retained for call-site/API parity with {@link SnapshotUtxoLsm}; the sink runs
   *     no depth-triggered inline fold, so this value is unused here.
   * @param durableTip the chain store's durable (immutable) tip slot, as the periodic caller of
   *     {@link #persistUpTo(long)} reads it, or {@code null} for no window bound.
   */
  public MultiForkUtxoSink(
      MultiForkUtxo forks,
      Object mainId,
      SnapshotUtxoLsm snapshotUtxo,
      LedgerPoint basePoint,
      int maxHistory,
      int foldEvery,
      LongSupplier durableTip) {
    if (durableTip != null && maxHistory < 1) {
      throw new IllegalArgumentException("maxHistory must be positive: " + maxHistory);
    }
    this.forks = forks;
    this.mainId = mainId;
    this.snapshotUtxo = snapshotUtxo;
    this.durableTip = durableTip;
    this.maxVolatileBlocks = durableTip == null ? Integer.MAX_VALUE : 2 * maxHistory;
    this.nextBoundCheckAt = maxVolatileBlocks;
    this.basePoint = basePoint;
    this.currentPoint = basePoint;
    this.settledPoint = basePoint;
    this.settledHandle = forks.selected();
    forks.adopt(mainId);
    seedLineage(snapshotUtxo, basePoint);
    // Publish the (empty) base view so the live query view starts consistent with this sink.
    if (snapshotUtxo != null) {
      snapshotUtxo.adoptHandle(forks.selected());
    }
  }

  /** AD15: start the lineage from the checkpoint's recovered one, only if it ends at the base. */
  private void seedLineage(SnapshotUtxoLsm lsm, LedgerPoint base) {
    if (lsm == null || base == null) {
      return;
    }
    java.util.List<LedgerPoint> recovered = lsm.recoveredLineage();
    if (!recovered.isEmpty() && recovered.get(recovered.size() - 1).equals(base)) {
      lineage.addAll(recovered);
    }
  }

  private void noteLineage(LedgerPoint point) {
    lineage.addLast(point);
    while (lineage.size() > SnapshotUtxoLsm.MAX_LINEAGE_POINTS) {
      lineage.removeFirst();
    }
  }

  /** The lineage through {@code point} (oldest to newest) iff it ends exactly there, else null. */
  private java.util.List<LedgerPoint> lineageThrough(LedgerPoint point) {
    java.util.ArrayList<LedgerPoint> out = new java.util.ArrayList<>(lineage.size());
    for (LedgerPoint p : lineage) {
      if (p.slot() > point.slot()) {
        break;
      }
      out.add(p);
    }
    return !out.isEmpty() && out.get(out.size() - 1).equals(point) ? out : null;
  }

  /** As the 7-argument constructor, without a window bound (no fold from the apply path). */
  public MultiForkUtxoSink(
      MultiForkUtxo forks,
      Object mainId,
      SnapshotUtxoLsm snapshotUtxo,
      LedgerPoint basePoint,
      int maxHistory,
      int foldEvery) {
    this(forks, mainId, snapshotUtxo, basePoint, maxHistory, foldEvery, null);
  }

  /**
   * Production wiring: k = 2160 (window bound 4320 layers) and the fold-every-500 default for
   * call-site parity with {@link SnapshotUtxoLsm}.
   *
   * @param durableTip the chain store's durable (immutable) tip slot ({@link Long#MIN_VALUE} for
   *     none yet), the same value the periodic {@code overlay-checkpoint} task passes to {@link
   *     #persistUpTo(long)}
   */
  public MultiForkUtxoSink(
      MultiForkUtxo forks,
      Object mainId,
      SnapshotUtxoLsm snapshotUtxo,
      LedgerPoint basePoint,
      LongSupplier durableTip) {
    this(forks, mainId, snapshotUtxo, basePoint, 2160, FOLD_EVERY, durableTip);
  }

  /** As the production constructor, without a window bound. */
  public MultiForkUtxoSink(
      MultiForkUtxo forks, Object mainId, SnapshotUtxoLsm snapshotUtxo, LedgerPoint basePoint) {
    this(forks, mainId, snapshotUtxo, basePoint, 2160, FOLD_EVERY, null);
  }

  @Override
  public synchronized void applyBlock(LedgerPoint point, byte[] rawBlock) {
    applyForward(point, rawBlock, java.util.List.of());
  }

  /**
   * B3.4b (lode/plan/leios-block-adoption-milestone.md): apply a rolled-forward RB together with
   * the transaction bodies of the Endorser Block(s) it anchors, so an EB-carried spend is folded
   * into the selected fork's UTxO — not just the RB's own txs. Without this the multi-peer
   * producer's UTxO is incomplete on a Leios net and forges double-spends.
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
   * Fast-restart parallel-replay seam (part 3): apply a block whose UTxO forward diff was
   * precomputed off the fold thread. Byte-identical to {@link #applyForward} — same idempotency
   * guard, same {@code forks.apply}, same publish — only the pure decode+hash of the diff was
   * lifted off this thread. Package-visible; {@link #applyDecoded} drives it.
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
      // pre-Conway / unknown era — nothing to apply (matches SnapshotUtxoLsm). The block is still
      // on the chain: record it so a later rollback onto it is recognised as hash-exact (ZD61).
      noteLineage(point);
      if (currentHandleExact) {
        recorded.put(point.slot(), point);
      }
      return;
    }
    // F2: report the block to the live UTxO counter before applying — pre-images come from the
    // parent handle, exactly as SnapshotUtxoLsm.applyDiff captures them. The sink publishes the
    // layer right after (publish), so the adopted live view and the count move together.
    if (snapshotUtxo != null) {
      snapshotUtxo.noteAppliedLayer(point, forks.handle(mainId), diff);
    }
    forks.apply(mainId, diff, point.slot());
    currentHandleExact = currentHandleExact || (settledPoint != null && settledPoint.equals(point));
    volatilePoints.addLast(point);
    noteLineage(point);
    if (currentHandleExact) {
      volatileHandles.addLast(new HandleCheckpoint(point, forks.handle(mainId)));
      recorded.put(point.slot(), point);
    }
    currentPoint = point;
    if (snapshotUtxo != null) {
      snapshotUtxo.setLivePoint(point); // keep the live view's applied point + #75 health current
    }
    // NO inline fold here. Folding a block into the shared overlay runs is settled state that
    // rollbackTo cannot undo (it only truncates volatile layers — LedgerHandle#truncateTo, "a chain
    // walk, never a value-undo"). The old depth-triggered fold ("prefix ≥ maxHistory deep in the
    // SELECTED fork") used this fork's VOLATILE depth as its bound, which decouples from the
    // canonical committed frontier under churn (a private/orphaned fork's blocks settle once the
    // sink's volatile window crosses maxHistory even though they are < k deep on the committed
    // chain). A trusted-seed deep re-anchor then rolls back BELOW that folded frontier and the
    // orphaned creates/spends stay permanently in the runs — a funded UTxO silently reads 0 until a
    // resync wipes the runs (RCA: lode/research/storage/utxo-reorg-view-corruption.md). Folding is
    // therefore delegated entirely to #persistUpTo(durableSlot), bounded by the ChainDb's DURABLE
    // (immutable) tip, so an un-committed fork's blocks are NEVER folded and a deep re-anchor's
    // truncateTo fully reverts them — restoring the "no value-undo needed" invariant. The durable
    // tip lags the live tip by ~k, so the volatile window folded away by persistUpTo stays bounded.
    publish();
    boundVolatileWindow();
  }

  /**
   * The window bound (class Javadoc): once the volatile window holds {@link #maxVolatileBlocks}
   * layers, make the periodic caller's own {@code persistUpTo(durableTip)} call here. It folds only
   * at or below the durable tip, exactly as the periodic call would. When it could fold nothing
   * (the durable tip lags the window), the next try waits for another quarter bound of blocks.
   */
  private void boundVolatileWindow() {
    if (durableTip == null || volatilePoints.size() < nextBoundCheckAt) {
      return;
    }
    long tip = durableTip.getAsLong();
    try {
      persistUpTo(tip);
    } catch (RuntimeException e) {
      // An IO fault in the checkpoint/compaction (disk full, ...) must not fail the block apply:
      // the periodic caller logs and retries the same way, and a throw here would make
      // ReorgCoordinator roll back and halt a catch-up / boot replay for the whole fault. Errors
      // (OutOfMemoryError, ...) still propagate.
      LOG.log(
          System.Logger.Level.WARNING,
          "UTxO window bound: persistUpTo(durableTip="
              + tip
              + ") failed; retrying at the next check",
          e);
    } finally {
      // Always advance, so a persistent fault retries once per quarter bound, not on every block.
      nextBoundCheckAt = Math.max(maxVolatileBlocks, volatilePoints.size() + maxVolatileBlocks / 4);
    }
  }

  /** The number of volatile layers on the selected fork (the window the bound keeps small). */
  public synchronized int volatileDepth() {
    return volatilePoints.size();
  }

  /**
   * One-line retained range for the wbheld ancestor diagnostic ({@code
   * -Dcardano.bean.multipeer.ledgerGate.ancestorDiag=true}): the volatile handle window, the
   * settled point, whether the live handle is hash-exact, and the recorded slot window. Read-only;
   * callers log it when a fork's ancestor has no handle.
   */
  public synchronized String diagRetainedRange() {
    String handles =
        volatileHandles.isEmpty()
            ? "none"
            : volatileHandles.peekFirst().point().slot()
                + ".."
                + volatileHandles.peekLast().point().slot()
                + "#"
                + volatileHandles.size();
    String recordedRange =
        recorded.isEmpty()
            ? "none"
            : recorded.firstKey() + ".." + recorded.lastKey() + "#" + recorded.size();
    return "handles=["
        + handles
        + "] settled="
        + (settledPoint == null ? "none" : String.valueOf(settledPoint.slot()))
        + " exact="
        + currentHandleExact
        + " recorded=["
        + recordedRange
        + "]";
  }

  /**
   * Fast-restart parallel-replay seam (part 3): apply a block whose UTxO forward diff was
   * precomputed off the fold thread. A {@code decoded} carrier applies its precomputed diff
   * directly (byte-identical to {@link #applyForward}); a {@code !decoded} carrier re-decodes via
   * {@link #applyBlock}, exactly as the serial path would. Only ever driven on the single
   * boot-replay thread, before the follow starts.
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
    // SnapshotUtxoLsm#rollbackTo). A reorg deeper than our volatile window is never honest Praos;
    // the
    // ChainDb is the authority there, so we still truncate (truncateTo below the bottom layer
    // yields
    // the bare base, reading straight from the settled backing).
    // HC21: every pin above the target is off the chain this sink settles from now on; lower its
    // threshold before any block of the new branch can fold.
    if (snapshotUtxo != null) {
      snapshotUtxo.lowerPinThresholds(point);
    }
    Optional<LedgerHandle> exact = handleAt(point);
    LedgerHandle truncated = exact.orElseGet(() -> forks.handle(mainId).truncateTo(point.slot()));
    forks.replace(mainId, truncated);
    // Drop everything above the target; a same-slot sibling is not the target (hash-exact).
    while (!volatilePoints.isEmpty() && above(volatilePoints.peekLast(), point)) {
      volatilePoints.removeLast();
    }
    while (!volatileHandles.isEmpty() && above(volatileHandles.peekLast().point(), point)) {
      volatileHandles.removeLast();
    }
    while (!lineage.isEmpty() && above(lineage.peekLast(), point)) {
      lineage.removeLast();
    }
    recorded.tailMap(point.slot(), false).clear();
    currentPoint = point;
    // wbheld: losing exactness here blinds the ancestor reads the ledger gate needs — every later
    // in-window fork then holds (HELD_UNJUDGED) while forwards keep working. Name the transition
    // at the source (the gate only sees the resulting miss) so the next hold is diagnosable from
    // the log alone. While inexact no new checkpoints are recorded, and each settle drops the
    // checkpoints at or below its target: exactness returns only when a rollback lands on a
    // checkpoint the settle frontier has not passed yet; once the frontier passes the loss point
    // nothing is retained anymore, a blindness that lasts until a restart re-folds the window.
    boolean wasExact = currentHandleExact;
    currentHandleExact = exact.isPresent();
    if (wasExact && !currentHandleExact) {
      recorded.clear();
      LOG.log(
          System.Logger.Level.WARNING,
          "UTxO ancestor handle no longer exact after rollbackTo "
              + point
              + "; retained "
              + diagRetainedRange());
    } else if (!wasExact && currentHandleExact) {
      LOG.log(
          System.Logger.Level.INFO,
          "UTxO ancestor handle exact again after rollbackTo "
              + point
              + "; retained "
              + diagRetainedRange());
    } else if (!currentHandleExact) {
      recorded.clear();
    }
    if (snapshotUtxo != null) {
      snapshotUtxo.setLivePoint(point);
      // F2: the truncated layers leave the live UTxO count (the settled backing is untouched).
      snapshotUtxo.noteLayersDroppedAbove(point.slot());
    }
    publish();
  }

  @Override
  public Optional<LedgerPoint> appliedPoint() {
    return Optional.ofNullable(currentPoint);
  }

  /**
   * The highest point {@link #persistUpTo} can settle to, whatever the chain store's durable tip:
   * the applied point, bounded by the same HC21 anchor slot. The shutdown seals the η checkpoint
   * and folds the ledger checkpoint at no block above it, so the three files name the block the
   * UTxO frontier lands on. With past points off (no anchor bound) it is {@link #appliedPoint()}.
   * Empty when no volatile or settled point lies at or below the bound.
   */
  public synchronized Optional<LedgerPoint> persistCeilingPoint() {
    LongSupplier anchor = pastPointAnchorSlot;
    if (anchor == null || currentPoint == null) {
      return appliedPoint();
    }
    long bound = Math.min(currentPoint.slot(), anchor.getAsLong());
    LedgerPoint target = highestVolatileAtOrBelow(bound);
    if (target == null && settledPoint != null && settledPoint.slot() <= bound) {
      target = settledPoint; // everything at or below the bound is already settled
    }
    return Optional.ofNullable(target);
  }

  /**
   * The slot ceiling for the periodic η fold: {@link Long#MAX_VALUE} (no bound) while past points
   * are off, so the default path is unchanged; with the HC21 anchor bound on, the slot of {@link
   * #persistCeilingPoint()}, or {@link Long#MIN_VALUE} when no point lies at or below it.
   */
  public synchronized long nonceFoldCeilingSlot() {
    if (pastPointAnchorSlot == null) {
      return Long.MAX_VALUE;
    }
    return persistCeilingPoint().map(LedgerPoint::slot).orElse(Long.MIN_VALUE);
  }

  @Override
  public synchronized boolean realignTo(LedgerPoint resumePoint) {
    // Mirror SnapshotUtxoLsm#realignTo: rewind the applied point BACKWARD only, so a re-followed
    // window is re-applied rather than skipped by the idempotency guard. Never advance forward.
    LedgerPoint at = currentPoint;
    if (resumePoint == null || at == null || resumePoint.slot() >= at.slot()) {
      return false;
    }
    if (snapshotUtxo != null) {
      snapshotUtxo.lowerPinThresholds(resumePoint); // HC21, as in rollbackTo
    }
    Optional<LedgerHandle> exact = handleAt(resumePoint);
    LedgerHandle truncated =
        exact.orElseGet(() -> forks.handle(mainId).truncateTo(resumePoint.slot()));
    forks.replace(mainId, truncated);
    while (!volatilePoints.isEmpty() && volatilePoints.peekLast().slot() > resumePoint.slot()) {
      volatilePoints.removeLast();
    }
    while (!volatileHandles.isEmpty()
        && volatileHandles.peekLast().point().slot() > resumePoint.slot()) {
      volatileHandles.removeLast();
    }
    while (!lineage.isEmpty() && lineage.peekLast().slot() > resumePoint.slot()) {
      lineage.removeLast();
    }
    recorded.tailMap(resumePoint.slot(), false).clear();
    currentPoint = resumePoint;
    // wbheld: same blinding transition as rollbackTo above — name it at the source.
    boolean wasExact = currentHandleExact;
    currentHandleExact = exact.isPresent();
    if (wasExact && !currentHandleExact) {
      recorded.clear();
      LOG.log(
          System.Logger.Level.WARNING,
          "UTxO ancestor handle no longer exact after realignTo "
              + resumePoint
              + "; retained "
              + diagRetainedRange());
    } else if (!wasExact && currentHandleExact) {
      LOG.log(
          System.Logger.Level.INFO,
          "UTxO ancestor handle exact again after realignTo "
              + resumePoint
              + "; retained "
              + diagRetainedRange());
    } else if (!currentHandleExact) {
      recorded.clear();
    }
    if (snapshotUtxo != null) {
      snapshotUtxo.setLivePoint(resumePoint);
      // F2: the truncated layers leave the live UTxO count (the settled backing is untouched).
      snapshotUtxo.noteLayersDroppedAbove(resumePoint.slot());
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
    // F2: the settled window relocates into the runs without changing the live set.
    snapshotUtxo.noteLayersFolded(currentPoint.slot());
    volatilePoints.clear();
    volatileHandles.clear();
    recorded.clear();
    settledPoint = currentPoint;
    settledHandle = currentHandleExact ? forks.selected() : null; // ZD61: fail closed
    snapshotUtxo.checkpointResume(currentPoint, true, lineageThrough(currentPoint));
    publish();
  }

  /**
   * <b>Bounded checkpoint (Option C).</b> Fold + checkpoint the selected fork only up to {@code
   * durableSlot} — the chain store's DURABLE (immutable) tip — instead of the live tip {@link
   * #persist} uses. Because the {@link com.zw3rk.bean.storage.ChainDb} keeps its most recent {@code
   * k} blocks in an in-memory volatile fragment that a non-clean restart loses, its durable tip is
   * structurally {@code live_tip − k}; checkpointing the overlay at the live tip (as {@link
   * #persist} did on the 60s cadence, #83) left the durable checkpoint ~k blocks AHEAD of the chain
   * store, forcing a deep {@code REALIGN_TO_TIP} over the {@code (tip, checkpoint]} window on every
   * restart (the #131 realign trigger). Bounding the checkpoint to the durable tip keeps it
   * at/below the recoverable chain tip, so the startup reconciliation {@code RESUME}s instead.
   *
   * <p>Folds only the settled (≥k-deep) common prefix at or below a REAL on-chain volatile point ≤
   * {@code durableSlot}, and only when it advances the flushed frontier — so the checkpoint slot
   * always equals {@link SnapshotUtxoLsm#highestFlushedSlot()} (the reload consistency guard holds)
   * and never exceeds {@code durableSlot}. Mirrors the inline fold cadence in {@link #applyForward}
   * ({@code foldThrough} at a real point, then {@code checkpointResume(point, false)}), differing
   * only in the timer trigger and the durable-tip bound. Folding nothing leaves the last consistent
   * checkpoint untouched.
   *
   * @param durableSlot the chain store's durable (immutable) tip slot, or {@link Long#MIN_VALUE}
   *     for "no durable tip yet" (a no-op).
   */
  public synchronized void persistUpTo(long durableSlot) {
    if (currentPoint == null || snapshotUtxo == null) {
      return;
    }
    long bound = Math.min(currentPoint.slot(), durableSlot);
    LongSupplier anchor = pastPointAnchorSlot;
    if (anchor != null) {
      // HC21 F3 / R3-1: never past the window's anchor, whatever the chain store's durable tip.
      bound = Math.min(bound, anchor.getAsLong());
    }
    LedgerPoint target = highestVolatileAtOrBelow(bound);
    if (target == null || target.slot() <= snapshotUtxo.highestFlushedSlot()) {
      return; // nothing new to durably settle at or below the chain store's durable tip
    }
    forks.foldThrough(target.slot()); // settle the ≥k-deep prefix into the shared overlay runs
    // F2: those settled layers relocate into the runs without changing the live set — consume
    // their reported deltas so a later drop cannot subtract them twice.
    snapshotUtxo.noteLayersFolded(target.slot());
    while (!volatilePoints.isEmpty() && volatilePoints.peekFirst().slot() <= target.slot()) {
      volatilePoints.removeFirst();
    }
    while (!volatileHandles.isEmpty()
        && volatileHandles.peekFirst().point().slot() <= target.slot()) {
      volatileHandles.removeFirst();
    }
    recorded.headMap(target.slot(), false).clear(); // below the settled point is not truncatable
    settledPoint = target;
    // ZD61: the slot-truncated handle is hash-exact only while the layers are known to be the
    // recorded chain. After a rollback/realign onto a point with no retained handle the layers may
    // still carry a displaced same-slot block, so serve nothing rather than a possibly inexact
    // state (handleAt then fails closed for the settled point).
    settledHandle = currentHandleExact ? forks.handle(mainId).truncateTo(target.slot()) : null;
    // The runs were just flushed by foldThrough to target.slot(); persist the durable resume point
    // +
    // compact (checkpoint slot == highestFlushedSlot, so the reload consistency guard holds).
    snapshotUtxo.checkpointResume(target, false, lineageThrough(target));
    publish();
  }

  /**
   * HC21 F3: with LocalStateQuery past points served or shadowed, keep the window's anchor pinnable
   * through every settle. The resolver's window is the ledger's newest {@code k + 1} points, its
   * anchor the oldest; the settle ({@link #persistUpTo}) is bounded by the chain store's durable
   * tip (its tip minus k), and the chain store leads the sinks during every adoption (the block is
   * stored first) and by many blocks in catch-up, so that bound alone can fold past the anchor and
   * drop its handle. From now on a settle also stops at {@code anchorSlot}, the ledger's published
   * anchor (a lock-free read, {@code LedgerState#pastPointAnchorSlot}).
   *
   * <p>R3-1: the bound is the anchor's slot, not a count of points. Whenever the chain store does
   * not lead the ledger (quiet, and at shutdown) the anchor is the durable tip itself, so the UTxO
   * frontier lands on the chain store's settled tip, the point the settled ledger and η checkpoints
   * key to, and a TRUST restart validates. A block the ledger never commits (rejected after the
   * UTxO applied it) does not move the anchor. Call once, at wiring, before following.
   *
   * @param anchorSlot the window's anchor slot ({@link Long#MAX_VALUE} for none)
   */
  public synchronized void retainPastPointWindow(LongSupplier anchorSlot) {
    pastPointAnchorSlot = java.util.Objects.requireNonNull(anchorSlot, "anchorSlot");
  }

  /**
   * The newest volatile point on the selected fork whose slot is at or below {@code slot}, or
   * {@code null} if none is that low. {@link #volatilePoints} is ordered oldest→newest, so the last
   * point at or below the bound is the highest — the safe settle target for {@link #persistUpTo}.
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

  /**
   * The selected fork's current handle (the live view this sink publishes).
   *
   * <p>Synchronized because the Leios vote pulse now reads this off the follow thread (alongside
   * Gate B, its original caller); {@link MultiForkUtxo} is single-writer with no internal
   * synchronization of its own, so every reader crossing threads must go through this monitor.
   */
  public synchronized LedgerHandle selectedHandle() {
    return forks.selected();
  }

  /**
   * Return the immutable selected-fork handle at precisely {@code point}, including its block hash.
   * No slot-only fallback is permitted: absence means the sink is lagging, the point is on another
   * fork, or it has fallen below retained history, and speculative validation must fail closed.
   */
  public synchronized Optional<LedgerHandle> handleAt(LedgerPoint point) {
    if (point == null) {
      return Optional.empty();
    }
    if (LedgerPoint.ORIGIN.equals(point)) {
      // H2: an ORIGIN anchor on a genesis-based sink (nothing settled since a from-genesis boot)
      // is the genesis base handle — the same state pin(ORIGIN) pins via genesisBase().
      // Snapshot-seeded sinks stay empty, so the gate holds instead of judging the wrong state.
      return genesisBase() ? Optional.ofNullable(settledHandle) : Optional.empty();
    }
    if (point.equals(currentPoint) && currentHandleExact) {
      return Optional.of(forks.handle(mainId));
    }
    for (HandleCheckpoint checkpoint : volatileHandles) {
      if (checkpoint.point().equals(point)) {
        return Optional.of(checkpoint.handle());
      }
    }
    if (point.equals(settledPoint)) {
      return Optional.ofNullable(settledHandle);
    }
    // ZD61: a recorded on-chain point above the settled point has no retained handle (it was
    // recorded without one, e.g. a diff-less block, or after a recovery); the slot-truncated
    // selected handle is its exact state because the layers are exactly the recorded chain.
    if (currentHandleExact
        && settledPoint != null
        && point.slot() > settledPoint.slot()
        && point.equals(recorded.get(point.slot()))) {
      return Optional.of(forks.handle(mainId).truncateTo(point.slot()));
    }
    return Optional.empty();
  }

  /**
   * HC21: pin the UTxO exactly at {@code point} for a LocalStateQuery acquisition: the hash-exact
   * {@link #handleAt} handle, registered with the live store's undo log so the pin keeps answering
   * {@code point} forever (see {@code UtxoPinRegistry}). Empty when the exact point is not retained
   * (another fork, below the settled point, an inexact window after a recovery) or there is no live
   * store to pin against. Under this sink's monitor, so no fold or rollback interleaves.
   *
   * <p>Pins never clamp {@link #persistUpTo}: the window bound and the durable-tip fold contract
   * are unchanged; each pin's undo log records what a fold past it overwrites instead.
   */
  @Override
  public synchronized Optional<UtxoPin> pin(LedgerPoint point) {
    if (snapshotUtxo == null) {
      return Optional.empty();
    }
    if (LedgerPoint.ORIGIN.equals(point)) {
      // HC21 Origin: the genesis UTxO, while nothing has settled since genesis. The pin is
      // registered at Origin's slot (-1), so every settled write (slot >= 0) is logged into it.
      return genesisBase() ? snapshotUtxo.pin(point, settledHandle) : Optional.empty();
    }
    Optional<LedgerHandle> exact = handleAt(point);
    if (exact.isEmpty()) {
      return Optional.empty();
    }
    return snapshotUtxo.pin(point, exact.get());
  }

  /**
   * HC21 Origin: whether this sink started at genesis ({@link LedgerPoint#GENESIS}, a from-genesis
   * boot) and has settled nothing since, so its settled handle is the genesis UTxO.
   */
  private boolean genesisBase() {
    return LedgerPoint.GENESIS.equals(basePoint)
        && basePoint.equals(settledPoint)
        && settledHandle != null;
  }

  /**
   * HC21 Origin: whether the UTxO is the genesis UTxO with nothing applied yet: a from-genesis boot
   * before its first block, where Origin is the past-point window's anchor.
   */
  public synchronized boolean atGenesis() {
    return genesisBase() && basePoint.equals(currentPoint);
  }

  @Override
  public int pinCount() {
    return snapshotUtxo == null ? 0 : snapshotUtxo.pinCount();
  }

  @Override
  public long pinLogEntries() {
    return snapshotUtxo == null ? 0 : snapshotUtxo.pinLogEntries();
  }

  @Override
  public long pinLogBytes() {
    return snapshotUtxo == null ? 0 : snapshotUtxo.pinLogBytes();
  }

  /** Whether {@code p} lies above {@code target}: later slot, or a same-slot different block. */
  private static boolean above(LedgerPoint p, LedgerPoint target) {
    return p.slot() > target.slot() || (p.slot() == target.slot() && !p.equals(target));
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
   * first four segments, or the CIP-176 non-segregated body (task #184) via {@link
   * ConwayShapedBody}.
   */
  private static Map<UtxoKey, UtxoLookup> diffOf(
      byte[] rawBlock, java.util.List<byte[]> ebTxBodies) {
    BlockView block = BlockView.decode(rawBlock);
    if (block.isConway() || block.isDijkstra()) {
      return UtxoBlockDiff.of(ConwayShapedBody.of(block), ebTxBodies);
    }
    return null;
  }
}
