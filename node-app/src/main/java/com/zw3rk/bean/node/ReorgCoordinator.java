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

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.observability.trace.TraceEvents;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Drives a reorg across the chain store and the derived state together (Stage B2 of {@code
 * lode/plan/chain-selection-multi-peer.md}): switch the {@link ChainDb} to the chosen branch (B1's
 * {@link ChainDb#switchToFork}), roll the {@link BlockSink} back to the common ancestor, and
 * re-apply the branch. This is the single operation chain selection (Stage D/E) invokes once it has
 * decided a candidate branch is preferred — the comparator decides <em>whether</em> to switch; the
 * coordinator <em>executes</em> the switch consistently.
 *
 * <p><b>Ordering &amp; consistency.</b> The storage switch goes first because it is atomic and
 * self-restoring (a {@code >k} reorg or a non-linking branch is refused without mutating the
 * chain). Only when it succeeds do we touch the sinks — so a refused switch leaves <em>both</em>
 * the chain and the derived state untouched. Each sink now supports precise rollback (the {@code
 * GovernanceTracker} gap closed in B2; {@code SnapshotUtxo} and {@code LedgerStateTracker} already
 * had it; the enactors re-arm at the epoch boundary), so {@code rollbackTo} then per-block {@code
 * applyBlock} reproduces exactly the state the branch would have if applied from the ancestor.
 *
 * <p><b>Locks (E21).</b> The order is: this coordinator's monitor, then the sink <em>adoption
 * scope</em> ({@link BlockSink#adoptionScope()}: the {@code AdoptionSinkCoordinator} ordering lock
 * plus the mempool's reorg-in-flight), then the {@link ChainDb} monitor, which is held only for the
 * store switch itself (never across a sink call, and never taken by this class directly). Every
 * {@code reorg} overload opens the scope BEFORE the store switch and closes it after the batch
 * closes, so sinks apply strictly in chain order and a local self-adopt lands wholly before or
 * wholly after the adoption. The forge's {@code ChainDb} append takes only the store monitor and so
 * never waits for a sink.
 *
 * <p>The branch's blocks must already be fetched and validated — the coordinator does not fetch or
 * re-validate; it commits a decision. {@code sink} may be {@code null} (persist-only follow), in
 * which case only the storage switches.
 */
public final class ReorgCoordinator {

  private static final System.Logger LOG = System.getLogger(ReorgCoordinator.class.getName());

  /**
   * P3 — the chain store could not be rolled back after a failed apply, so it is left LEADING the
   * derived sinks: a later adoption computes its common ancestor from the advanced store and
   * gap-skips the unapplied blocks through the per-sink idempotency guards (σ-drift #35). {@link
   * ChainDb#rollbackTo} refuses a target outside the volatile fragment or a roll deeper than {@code
   * k}; the recovery used to ignore that boolean and print a rollback that never happened. The
   * original apply failure is attached as the cause.
   */
  public static final class ChainRollbackRefusedException extends IllegalStateException {
    public ChainRollbackRefusedException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** One block of the new branch: its {@link ChainDb} form, its point, and its raw block bytes. */
  public record ForkBlock(ChainDb.Block stored, LedgerPoint point, byte[] rawBlock) {
    public ForkBlock {
      rawBlock = rawBlock.clone();
    }
  }

  private final ChainDb chainDb;
  private final BlockSink sink;

  public ReorgCoordinator(ChainDb chainDb, BlockSink sink) {
    this.chainDb = chainDb;
    this.sink = sink;
  }

  /**
   * Switch to {@code newBranch} forked at {@code commonAncestorHash} / {@code commonAncestorPoint}.
   * Returns {@code false} (changing nothing) if the storage switch is refused (a {@code >k} reorg,
   * an unknown ancestor, or a non-linking branch — see {@link ChainDb#switchToFork}); the sinks are
   * then left untouched.
   */
  public synchronized boolean reorg(
      byte[] commonAncestorHash, LedgerPoint commonAncestorPoint, List<ForkBlock> newBranch) {
    return reorg(commonAncestorHash, commonAncestorPoint, newBranch, false, () -> {}, () -> {});
  }

  /**
   * Coordinated-switch variant for speculative consensus state. {@code beforeReadinessPublish} runs
   * after every branch block has reached the sinks but before {@link BlockSink#endReorgBatch} may
   * republish exact-tip forge readiness. If that commit itself fails, {@code restoreConsensusState}
   * restores the prior speculative state before the failure escapes. Once the commit succeeds, a
   * later close failure keeps the new state: the store and sinks have already switched, and
   * restoring only consensus state would split the exact tip.
   */
  public synchronized boolean reorg(
      byte[] commonAncestorHash,
      LedgerPoint commonAncestorPoint,
      List<ForkBlock> newBranch,
      Runnable beforeReadinessPublish,
      Runnable restoreConsensusState) {
    return reorg(
        commonAncestorHash,
        commonAncestorPoint,
        newBranch,
        false,
        beforeReadinessPublish,
        restoreConsensusState);
  }

  /**
   * As {@link #reorg(byte[], LedgerPoint, List)} but, when {@code allowDeepRollback}, permit a fork
   * deeper than {@code k} (#183 LF-2). This is <b>only</b> for re-anchoring onto an
   * <em>operator-trusted</em> seed's authoritative chain (the seed defines canonical, so a {@code
   * >k} divergence means bean is on the wrong fork and must roll back to converge — banning the
   * seed wedges the node). The storage half's other safety checks (real stored ancestor, linking
   * branch) are unchanged; only the depth bound is relaxed, and only here. The sinks then roll and
   * re-apply exactly as for a normal reorg.
   */
  public synchronized boolean reorg(
      byte[] commonAncestorHash,
      LedgerPoint commonAncestorPoint,
      List<ForkBlock> newBranch,
      boolean allowDeepRollback) {
    return reorg(
        commonAncestorHash, commonAncestorPoint, newBranch, allowDeepRollback, () -> {}, () -> {});
  }

  /**
   * A block of the new branch whose sink apply threw. The chain store and the sinks are already
   * back at the block before it ({@code index == 0}: the common ancestor).
   */
  public record RejectedBlock(int index, LedgerPoint point, RuntimeException cause) {}

  /** What {@link #reorgReporting} did: switched, refused by the store, or one block rejected. */
  public record SwitchResult(boolean switched, RejectedBlock rejected) {}

  /**
   * CON-17: what {@link #reorgReportingGuarded} did — the switch result, the displaced suffix
   * snapshotted atomically with the switch, and whether the commit guard aborted before anything
   * mutated (in which case {@code result} is {@code (false, null)} and {@code displaced} is empty).
   */
  public record GuardedSwitch(
      SwitchResult result, List<StoredBlock> displaced, boolean guardAborted) {}

  /** Carries a {@link RejectedBlock} out of the apply loop; never leaves this class. */
  private static final class BranchBlockRejected extends RuntimeException {
    private final transient RejectedBlock block;

    BranchBlockRejected(RejectedBlock block) {
      super(null, block.cause(), false, false);
      this.block = block;
    }
  }

  /**
   * CON-17: as {@link #reorgReporting(byte[], LedgerPoint, List, boolean)}, but the FOLLOW-5 commit
   * guard is re-checked and the displaced suffix is snapshotted atomically with the store switch —
   * under one acquisition of the chain store's monitor (inside this coordinator's ordering scope).
   * A locally forged block appends to the {@link ChainDb} under the store monitor only, so it lands
   * either strictly before the guard re-check (the re-check sees the new tip and aborts to a benign
   * keep, with nothing mutated) or strictly after the switch (on the new branch, like any
   * post-commit arrival) — never in the window where the old two-step sequence ({@code commitGuard}
   * → {@code displacedAbove} → {@code switchToFork} across separate acquisitions) rolled the fresh
   * forge off without the equal-height VRF tie-break or omitted it from {@code displaced} so {@code
   * restoreDisplaced} dropped it.
   *
   * <p>Lock order (E21) is coordinator → sink ordering scope → store monitor. The store monitor is
   * taken by {@link ChainDb#switchToForkGuarded} for exactly guard + probe + switch and released
   * before any sink runs, so a forge append never waits for the sink fan-out. This class never
   * holds the store monitor itself: on the fenced path the settle fence must be taken off the
   * monitor (it deadlocks with the settler otherwise), which {@code switchToForkGuarded} owns.
   *
   * @param commitGuard re-reads the live tip and asserts the candidate is still preferred; false
   *     aborts with {@code guardAborted == true} and no mutation
   * @param displacedProbe snapshots our chain strictly above the ancestor (the blocks a switch
   *     would displace); evaluated inside the atomic section so it cannot miss a racing forge
   */
  public synchronized GuardedSwitch reorgReportingGuarded(
      byte[] commonAncestorHash,
      LedgerPoint commonAncestorPoint,
      List<ForkBlock> newBranch,
      boolean allowDeepRollback,
      BooleanSupplier commitGuard,
      Supplier<List<StoredBlock>> displacedProbe) {
    return reorgReportingGuarded(
        commonAncestorHash,
        commonAncestorPoint,
        newBranch,
        allowDeepRollback,
        commitGuard,
        displacedProbe,
        true,
        null);
  }

  /**
   * Round 11 item 2: as {@link #reorgReportingGuarded}, but the switch emits no adoption event.
   * Only for the executor's {@code restoreDisplaced} repair path, which puts OUR OWN displaced
   * chain back after a rejected candidate: re-folding blocks we already adopted is not an
   * adoption, and tracing it would claim one (a rejected deep re-anchor must stay silent).
   */
  public synchronized GuardedSwitch reorgReportingGuardedWithoutAdoptionTrace(
      byte[] commonAncestorHash,
      LedgerPoint commonAncestorPoint,
      List<ForkBlock> newBranch,
      boolean allowDeepRollback,
      BooleanSupplier commitGuard,
      Supplier<List<StoredBlock>> displacedProbe) {
    return reorgReportingGuarded(
        commonAncestorHash,
        commonAncestorPoint,
        newBranch,
        allowDeepRollback,
        commitGuard,
        displacedProbe,
        false,
        null);
  }

  /**
   * BF7: judges one block of a branch on the live derived state at its parent, inside a {@link
   * #reorgJudgedGuarded} switch: when it runs, every sink holds exactly {@code parent}, and neither
   * the chain store nor any sink has seen {@code block}. To refuse the block it throws {@link
   * BlockNotAdmitted}; any other exception is handled as a sink failure would be.
   */
  @FunctionalInterface
  public interface BlockAdmission {
    void admit(int index, ForkBlock block, LedgerPoint parent);
  }

  /**
   * BF7: a {@link BlockAdmission} refused a block. {@code unjudged} says the judge could not form a
   * verdict on it (a hold, not a finding against the block); otherwise the block is invalid.
   */
  public static final class BlockNotAdmitted extends RuntimeException {
    private final boolean unjudged;

    public BlockNotAdmitted(String detail, boolean unjudged) {
      super(detail, null, false, false);
      this.unjudged = unjudged;
    }

    public boolean unjudged() {
      return unjudged;
    }
  }

  /**
   * BF7: the store tip was not a judged block's parent when it was to be linked, so something else
   * appended in between. Not a finding against the block: the caller keeps its chain and retries.
   * Defensive: the reorg batch withholds the forge's readiness for the whole judged switch.
   */
  public static final class JudgedSwitchRaced extends RuntimeException {
    public JudgedSwitchRaced(String detail) {
      super(detail, null, false, false);
    }
  }

  /**
   * BF7: as {@link #reorgReportingGuarded}, but no block of {@code newBranch} reaches the chain
   * store or a sink before {@code admission} has judged it on the live state at its parent.
   *
   * <p>Why: the multi-peer gate judges a fork below the tip on a read-only reconstruction of the
   * ancestor state, and that reconstruction cannot run an epoch transition. A fork whose ancestor
   * lies before a boundary and whose blocks lie after it could therefore never be judged, and an
   * enforcing gate held it for ever (the 2026-12-19 magic-164 tip freeze). Upstream's chain
   * selection validates such a candidate from the intersection's ledger state and ticks through the
   * boundary before the first block of the new epoch ({@code ChainSel.validateCandidate}, {@code
   * LedgerDB.validateFork}, {@code applyChainTick}). Bean's equivalent of that ledger state is the
   * live state rolled back by its journals, which is what a switch does anyway.
   *
   * <p>How: under the same commit guard and displaced-suffix probe, the store switches to the
   * ancestor alone (our blocks above it are displaced) and the sinks roll back to it. Then, block
   * by block inside the one adoption scope and reorg batch: judge the block on the live state at
   * its parent (the forward path's judge, which runs the epoch transition for the first block of a
   * new epoch and undoes it), link it into the store, apply it to the sinks. A refused block stops
   * the switch exactly like a block whose sink apply throws: the store and the sinks are left at
   * its parent and it is reported as {@link SwitchResult#rejected}, so the caller puts our own
   * chain back (the executor keeps the judged valid prefix instead when it is at least as long as
   * our displaced chain, as for any rejected block, see {@code
   * ChainDbReorgExecutor.restoreGuardAllows}; upstream keeps its own chain on equal length). The
   * batch is opened before the sinks roll back and keeps the forge's readiness withdrawn
   * throughout, so nothing is forged on the intermediate tips. A block is never linked into the
   * store before it is judged.
   *
   * <p>The intermediate tips (the ancestor, then each judged block) are published to readers of the
   * store one at a time, unlike an ordinary switch, which publishes the branch at once; a
   * chain-sync client sees the same roll back to the ancestor followed by the same roll forwards.
   */
  public synchronized GuardedSwitch reorgJudgedGuarded(
      byte[] commonAncestorHash,
      LedgerPoint commonAncestorPoint,
      List<ForkBlock> newBranch,
      boolean allowDeepRollback,
      BooleanSupplier commitGuard,
      Supplier<List<StoredBlock>> displacedProbe,
      BlockAdmission admission) {
    java.util.Objects.requireNonNull(admission, "admission");
    return reorgReportingGuarded(
        commonAncestorHash,
        commonAncestorPoint,
        newBranch,
        allowDeepRollback,
        commitGuard,
        displacedProbe,
        true,
        admission);
  }

  /**
   * BF7: judge block {@code i} of a judged switch on the live state at its parent (the sinks hold
   * exactly that parent here), then link it into the store as a forward extension of that parent. A
   * refusal throws before the store is touched. The link is guarded on the store tip still being
   * the parent: the reorg batch withholds the forge's readiness, so nothing else can append, and a
   * tip that moved anyway is refused rather than displaced.
   */
  private void admitAndLink(
      int i,
      List<ForkBlock> newBranch,
      byte[] commonAncestorHash,
      LedgerPoint commonAncestorPoint,
      BlockAdmission admission) {
    ForkBlock block = newBranch.get(i);
    LedgerPoint parent = i == 0 ? commonAncestorPoint : newBranch.get(i - 1).point();
    byte[] parentHash = i == 0 ? commonAncestorHash : newBranch.get(i - 1).stored().hash();
    admission.admit(i, block, parent);
    ChainDb.GuardedFork linked =
        chainDb.switchToForkGuarded(
            parentHash,
            List.of(block.stored()),
            false,
            () ->
                chainDb
                    .tip()
                    .map(tip -> java.util.Arrays.equals(tip.hash(), parentHash))
                    .orElse(parentHash.length == 0), // Origin: nothing above it yet
            List::of);
    if (linked.guardAborted()) {
      throw new JudgedSwitchRaced(
          "the store tip moved off the parent (slot "
              + (parent != null ? parent.slot() : -1L)
              + ") of the judged block at slot "
              + block.point().slot());
    }
    if (!linked.switched()) {
      // The store's own linkage rule (exact succession, CON-7) refused the block: a structural
      // fault of the block, which the ordinary switch would have refused before mutating.
      throw new IllegalStateException(
          "the store refused to link the judged block at slot "
              + block.point().slot()
              + " onto its parent at slot "
              + (parent != null ? parent.slot() : -1L));
    }
  }

  private synchronized GuardedSwitch reorgReportingGuarded(
      byte[] commonAncestorHash,
      LedgerPoint commonAncestorPoint,
      List<ForkBlock> newBranch,
      boolean allowDeepRollback,
      BooleanSupplier commitGuard,
      Supplier<List<StoredBlock>> displacedProbe,
      boolean traceAdoption,
      BlockAdmission admission) {
    ChainDb.GuardedFork[] store = new ChainDb.GuardedFork[1];
    SwitchStep step =
        stored -> {
          ChainDb.GuardedFork fork =
              chainDb.switchToForkGuarded(
                  commonAncestorHash, stored, allowDeepRollback, commitGuard, displacedProbe);
          store[0] = fork;
          if (!fork.switched()) {
            return ChainDb.ForkSwitch.REFUSED;
          }
          return fork.displaced() != null && !fork.displaced().isEmpty()
              ? ChainDb.ForkSwitch.APPLIED_DISPLACING_BLOCKS
              : ChainDb.ForkSwitch.APPLIED;
        };
    SwitchResult result =
        reportingReorg(
            commonAncestorHash, commonAncestorPoint, newBranch, step, traceAdoption, admission);
    ChainDb.GuardedFork fork = store[0];
    if (fork == null) {
      return new GuardedSwitch(result, List.of(), false);
    }
    if (fork.guardAborted()) {
      return new GuardedSwitch(new SwitchResult(false, null), List.of(), true);
    }
    return new GuardedSwitch(result, fork.displaced(), false);
  }

  /**
   * As {@link #reorg(byte[], LedgerPoint, List, boolean)}, but a branch block whose sink apply
   * throws is REPORTED instead of thrown, after the same per-block rollback of the store and the
   * sinks. Everything else still throws exactly as {@code reorg} does: an {@link Error}, a failure
   * that is node-wide wherever it occurs (a storage failure), a refused chain rollback ({@link
   * ChainRollbackRefusedException}), and a failure of the heal, of the sink rollback or of the
   * batch close — none of those says anything about the candidate's block.
   *
   * <p>Upstream: a block that fails validation ends its candidate and chain selection goes on with
   * the others ({@code ouroboros-consensus Storage/ChainDB/Impl/ChainSel.hs:1160-1183, :1313-1344}
   * at {@code release-ouroboros-consensus-4.2.0.0}); only storage failures are node-wide.
   */
  public synchronized SwitchResult reorgReporting(
      byte[] commonAncestorHash,
      LedgerPoint commonAncestorPoint,
      List<ForkBlock> newBranch,
      boolean allowDeepRollback) {
    return reportingReorg(
        commonAncestorHash,
        commonAncestorPoint,
        newBranch,
        stored -> chainDb.switchToForkReporting(commonAncestorHash, stored, allowDeepRollback),
        true,
        null);
  }

  private SwitchResult reportingReorg(
      byte[] commonAncestorHash,
      LedgerPoint commonAncestorPoint,
      List<ForkBlock> newBranch,
      SwitchStep step,
      boolean traceAdoption,
      BlockAdmission admission) {
    try {
      return new SwitchResult(
          reorg(
              commonAncestorHash,
              commonAncestorPoint,
              newBranch,
              () -> {},
              () -> {},
              true,
              step,
              traceAdoption,
              admission),
          null);
    } catch (BranchBlockRejected rejected) {
      return new SwitchResult(false, rejected.block);
    }
  }

  /** Switch the chain store and report the result from inside its commit section. */
  private interface SwitchStep {
    ChainDb.ForkSwitch switchStore(List<ChainDb.Block> stored);
  }

  /**
   * WS78: an {@link Error} during a switch skips every rollback below (they catch only {@link
   * RuntimeException}), so the chain store may lead the sinks — the σ-drift #35 state. The switch
   * must not continue from there: the node halts (NodeFatal) and restarts from its on-disk state.
   * Single-peer and multi-peer adoption both come through here.
   */
  private boolean reorg(
      byte[] commonAncestorHash,
      LedgerPoint commonAncestorPoint,
      List<ForkBlock> newBranch,
      boolean allowDeepRollback,
      Runnable beforeReadinessPublish,
      Runnable restoreConsensusState) {
    return reorg(
        commonAncestorHash,
        commonAncestorPoint,
        newBranch,
        beforeReadinessPublish,
        restoreConsensusState,
        false,
        stored -> chainDb.switchToForkReporting(commonAncestorHash, stored, allowDeepRollback),
        true,
        null);
  }

  /**
   * The single entry every overload funnels through: open the sink adoption scope BEFORE the store
   * switch and close it after the batch closes (E21), on every exit path.
   */
  private boolean reorg(
      byte[] commonAncestorHash,
      LedgerPoint commonAncestorPoint,
      List<ForkBlock> newBranch,
      Runnable beforeReadinessPublish,
      Runnable restoreConsensusState,
      boolean reportRejectedBlock,
      SwitchStep step,
      boolean traceAdoption,
      BlockAdmission admission) {
    // Phase timers (default off): when the scope opens, hand the bracket the moment this adoption
    // asked for it, so the wait for the ordering lock is visible as scopeWait.
    long enteredNanos = AdoptionPhaseTimers.ENABLED ? System.nanoTime() : 0L;
    try (BlockSink.AdoptionScope scope =
        sink == null ? BlockSink.AdoptionScope.NONE : sink.adoptionScope()) {
      if (AdoptionPhaseTimers.ENABLED) {
        AdoptionPhaseTimers t = AdoptionPhaseTimers.current();
        if (t != null) {
          t.entered(enteredNanos);
        }
      }
      return reorgUnguarded(
          commonAncestorHash,
          commonAncestorPoint,
          newBranch,
          beforeReadinessPublish,
          restoreConsensusState,
          reportRejectedBlock,
          step,
          traceAdoption,
          admission);
    } catch (Error fatal) {
      NodeFatal.fail(Thread.currentThread().getName() + " (reorg sink apply)", fatal);
      throw fatal;
    }
  }

  private boolean reorgUnguarded(
      byte[] commonAncestorHash,
      LedgerPoint commonAncestorPoint,
      List<ForkBlock> newBranch,
      Runnable beforeReadinessPublish,
      Runnable restoreConsensusState,
      boolean reportRejectedBlock,
      SwitchStep step,
      boolean traceAdoption,
      BlockAdmission admission) {
    // σ-drift instrumentation (#35): a real rollback (the prior tip leads the common ancestor) is
    // the only follow-path event that can drop derived state. Log its depth so a watched-pool stake
    // drop can be correlated with the exact reorg that caused it. Extensions (depth 0) are silent.
    long priorTipSlot = chainDb.tip().map(StoredBlock::slotNo).orElse(-1L);
    if (admission != null && sink == null) {
      // BF7: nothing holds the state a block would be judged on. Refuse before anything mutates.
      throw new IllegalStateException("a judged switch needs the derived state sinks");
    }
    // BF7: a judged switch first only rolls the store back to the ancestor; each block is linked
    // in the apply loop below, after it was judged.
    List<ChainDb.Block> stored =
        admission != null ? List.of() : newBranch.stream().map(ForkBlock::stored).toList();
    // Phase timers (default off; instrumentation only): null unless the flag is on and this
    // thread holds an open bracket. Every mark below is guarded by that null check.
    AdoptionPhaseTimers t = AdoptionPhaseTimers.ENABLED ? AdoptionPhaseTimers.current() : null;
    if (t != null) {
      t.shape(
          priorTipSlot,
          commonAncestorPoint != null ? commonAncestorPoint.slot() : -1L,
          newBranch.size());
      t.begin(AdoptionPhaseTimers.Phase.STORE_SWITCH);
    }
    ChainDb.ForkSwitch switchResult = step.switchStore(stored);
    if (t != null) {
      t.end(AdoptionPhaseTimers.Phase.STORE_SWITCH);
    }
    if (!switchResult.switched()) {
      return false; // refused: chain (and therefore derived state) untouched
    }
    boolean displacedChain = switchResult == ChainDb.ForkSwitch.APPLIED_DISPLACING_BLOCKS;
    if (commonAncestorPoint != null && priorTipSlot > commonAncestorPoint.slot()) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "[reorg] rollback depth=%d (tip slot %d → ancestor slot %d), +%d new block(s)",
              priorTipSlot - commonAncestorPoint.slot(),
              priorTipSlot,
              commonAncestorPoint.slot(),
              newBranch.size()));
    }
    if (sink != null) {
      // WP11: the chain store may LEAD the sinks — the ForgeLoop appends a self-forged block to
      // the ChainDb as part of the atomic forge step, but nothing feeds it through the sink chain.
      // When the network builds on bean's block, this adoption's common ancestor sits AT (or
      // above) that block, so its UTxO/ledger diff would be gap-skipped forever (live: canonical
      // magic-164 block 51922, bean-forged with 10 txs, invisible to bean's own query utxo/mempool
      // admission). Heal the gap here — the one place every multi-peer adoption commits — by
      // applying the missing local-chain blocks up to the ancestor, restoring the #35 invariant
      // ("the chain store must never lead the derived sinks") mechanically.
      //
      // Heal + rollback run OUTSIDE the Fix A batch bracket (below), i.e. per-block: a healed
      // self-forged block's txs must drain immediately (they are on-chain), and the rollback's
      // re-admit/revalidate must complete before the new branch applies — the batch covers ONLY the
      // new-branch apply loop, whose per-block prune is what O(chunks) batches.
      // P3: heal + rollback are GUARDED. They run outside the Fix A batch bracket (per-block, by
      // design — see above), but a throw from either used to escape with switchToFork's advance
      // already in place and NEITHER rollback run, leaving the store leading the sinks (the silent
      // gap-skip). Restore both to the common ancestor, loudly, then rethrow.
      boolean sinkRollbackAttempted = false;
      // BF7: a judged switch leaves the store at the bare ancestor until its first block is judged.
      // The sink rollback below re-arms the forge's exact-tip readiness at the rollback point when
      // no batch is open, and that point IS the store tip here (in an ordinary switch the tip is
      // already the branch tip, so it never matches). Open the batch first so readiness stays
      // withdrawn until the switch ends; an in-batch rollback only records the point.
      boolean batchOpen = false;
      if (admission != null) {
        sink.beginReorgBatch();
        batchOpen = true;
      }
      try {
        if (t != null) {
          t.begin(AdoptionPhaseTimers.Phase.HEAL);
        }
        healUnappliedLocalBlocks(commonAncestorPoint);
        if (t != null) {
          t.end(AdoptionPhaseTimers.Phase.HEAL);
        }
        if (commonAncestorPoint != null) {
          if (t != null) {
            t.begin(AdoptionPhaseTimers.Phase.ROLLBACK);
          }
          sinkRollbackAttempted = true;
          sink.rollbackTo(commonAncestorPoint); // null ⇒ bootstrap extend (sinks at the snapshot)
          if (t != null) {
            t.end(AdoptionPhaseTimers.Phase.ROLLBACK);
          }
        }
      } catch (RuntimeException healOrRollbackFailed) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[reorg] heal/rollback FAILED before the branch apply (ancestor slot %d) —"
                    + " restoring the chain store to the ancestor so it cannot lead the sinks"
                    + " (σ-drift #35): %s",
                commonAncestorPoint != null ? commonAncestorPoint.slot() : -1L,
                healOrRollbackFailed),
            healOrRollbackFailed);
        rollChainBackOrFail(commonAncestorHash, commonAncestorPoint, healOrRollbackFailed);
        if (batchOpen) {
          try {
            sink.endReorgBatch(); // BF7: never leave the forge's readiness withdrawn
          } catch (RuntimeException closeFailed) {
            healOrRollbackFailed.addSuppressed(closeFailed);
          }
        }
        if (sinkRollbackAttempted || healOrRollbackFailed.getSuppressed().length > 0) {
          // Failed heal compensation is just as unsafe as an initial rollback failure.
          // A partial composite rollback leaves derived state inconsistent even after the chain
          // store is restored. Treat it like a failed post-apply compensation, not a peer fault.
          NodeFatal.fail(
              Thread.currentThread().getName() + " (reorg heal/rollback recovery)",
              healOrRollbackFailed);
        }
        throw healOrRollbackFailed;
      }
      // Fix A (lode/plan/leios-adopt-throughput-under-load.md): bracket the per-block apply loop so
      // the mempool prune batches to ONE pass at chunk-end instead of once per adopted block —
      // O(blocks × mempool) → O(chunks × mempool). beginReorgBatch opens the batch (only
      // MempoolPruneBlockSink defers; every other sink no-ops); the finally's endReorgBatch flushes
      // the single pruneConfirmed against the fully-folded live UTxO on the success path, and is a
      // no-op on the failure path (the per-block catch below already rolled the sink back, clearing
      // the accumulation — so a partially-applied chunk never flushes a stale drain).
      if (t != null) {
        t.begin(AdoptionPhaseTimers.Phase.BEGIN_BATCH);
      }
      if (!batchOpen) {
        sink.beginReorgBatch();
      }
      if (t != null) {
        t.end(AdoptionPhaseTimers.Phase.BEGIN_BATCH);
        t.begin(AdoptionPhaseTimers.Phase.APPLY);
      }
      boolean consensusCommitAttempted = false;
      RuntimeException inFlight = null; // ZD163: what the batch close below would replace
      try {
        for (int i = 0; i < newBranch.size(); i++) {
          ReorgCoordinator.ForkBlock fb = newBranch.get(i);
          try {
            if (admission != null) {
              admitAndLink(i, newBranch, commonAncestorHash, commonAncestorPoint, admission);
            }
            sink.applyBlock(fb.point(), fb.rawBlock());
            if (t != null) {
              t.blockApplied();
            }
          } catch (RuntimeException applyFailed) {
            // INVARIANT (matching NodeFollower#persistFollowedBlock): the chain store must never
            // lead
            // the derived sinks. The follow sink is a CompositeBlockSink applied in order
            // (UTxO → LedgerDb → governance → … → LedgerStateTracker LAST); a sink that throws
            // mid-branch leaves the chainDb advanced (switchToFork already ran) while the sinks
            // after
            // it — crucially the LedgerStateTracker — never apply this block. A LATER adoption then
            // computes its common ancestor from the (advanced) chainDb and GAP-SKIPS the unapplied
            // blocks via the per-sink idempotency guard, so e.g. a pool registration's putPool is
            // dropped and the pool falls out of the leader distribution (σ-drift #35;
            // MultiPeerFollower
            // swallows the throw as a peer disconnect, so the gap is silent). Roll BOTH the sinks
            // and
            // the chain store back to the last fully-applied block so the failed block is
            // re-fetched
            // +
            // re-applied next adoption instead of being skipped, then rethrow.
            LedgerPoint backPoint = i == 0 ? commonAncestorPoint : newBranch.get(i - 1).point();
            Throwable rollbackFailed = null;
            if (backPoint != null) {
              try {
                sink.rollbackTo(backPoint);
              } catch (RuntimeException | Error rf) {
                rollbackFailed = rf;
                if (rf != applyFailed) {
                  applyFailed.addSuppressed(rf);
                }
                LOG.log(
                    System.Logger.Level.WARNING,
                    String.format(
                        "[reorg] sink rollback ALSO FAILED after apply failure at slot %d"
                            + " (target slot %d) — continuing to restore the chain store: %s",
                        fb.point().slot(), backPoint.slot(), rf),
                    rf);
              }
            }
            byte[] backHash = i == 0 ? commonAncestorHash : newBranch.get(i - 1).stored().hash();
            if (applyFailed instanceof BlockNotAdmitted
                || applyFailed instanceof JudgedSwitchRaced) {
              // BF7: judged and refused before the store or any sink saw it; nothing to unwind.
              LOG.log(
                  System.Logger.Level.WARNING,
                  String.format(
                      "[reorg] judged switch stopped at slot %d (block %d/%d): %s on the live"
                          + " state at its parent — %s",
                      fb.point().slot(),
                      i + 1,
                      newBranch.size(),
                      applyFailed instanceof BlockNotAdmitted refused
                          ? (refused.unjudged() ? "not judgeable" : "refused")
                          : "raced",
                      applyFailed.getMessage()));
            } else {
              LOG.log(
                  System.Logger.Level.WARNING,
                  String.format(
                      "[reorg] sink apply FAILED at slot %d (block %d/%d) — rolling chain+sinks"
                          + " back to slot %d to avoid a silent gap-skip (σ-drift #35): %s",
                      fb.point().slot(),
                      i + 1,
                      newBranch.size(),
                      backPoint != null ? backPoint.slot() : -1L,
                      applyFailed),
                  // The message alone hides WHERE a sink threw (e.g. an era-shape codec that
                  // indexes a segment past a non-segregated body). Emit the full stack trace so a
                  // live apply failure pins the exact file:line without a rebuild (#184).
                  applyFailed);
            }
            // P3: the chain half can be REFUSED (target outside the volatile fragment, or a roll
            // deeper than k — ChainDb.rollbackToLocked). Ignoring that boolean is what turned a
            // real inconsistency into a log line claiming a rollback that never happened.
            rollChainBackOrFail(backHash, backPoint, applyFailed);
            if (rollbackFailed != null) {
              // S6-4: a partially rewound composite is an integrity failure, regardless of
              // exception class. Restoring ChainDb alone does not restore the derived state.
              // Keep both failures and halt before another candidate can use that state.
              NodeFatal.fail(Thread.currentThread().getName() + " (reorg sink rollback)", applyFailed);
              throw applyFailed;
            }
            if (reportRejectedBlock && !NodeFatal.isNodeWide(applyFailed)) {
              throw new BranchBlockRejected(new RejectedBlock(i, fb.point(), applyFailed));
            }
            throw applyFailed;
          }
        }
        // Header/consensus state is part of the same exact-tip publication boundary as the ledger
        // sinks. Commit it while the batch is still closed to readers; MempoolPruneBlockSink's
        // endReorgBatch may publish forge readiness immediately after it returns.
        consensusCommitAttempted = true;
        if (t != null) {
          t.end(AdoptionPhaseTimers.Phase.APPLY);
          t.begin(AdoptionPhaseTimers.Phase.COMMIT);
        }
        beforeReadinessPublish.run();
        if (t != null) {
          t.end(AdoptionPhaseTimers.Phase.COMMIT);
        }
        // Round 11 item 2: the locli adoption event, after the commit (the store AND the fold are
        // on the new branch) but before the batch close (where the mempool sink flushes
        // RemoveTxs) — like upstream, whose ChainSel.switchTo traces AddedToCurrentChain after
        // the ledger commit and before the mempool sync. A branch that later fails the batch
        // close emits nothing more (its store half is repaired by the caller); a repair reorg
        // (restoreDisplaced) passes traceAdoption=false and stays silent.
        if (traceAdoption) {
          emitAdoptionEvent(newBranch, displacedChain);
        }
      } catch (RuntimeException switchFailed) {
        inFlight = switchFailed;
        if (consensusCommitAttempted) {
          try {
            restoreConsensusState.run();
          } catch (RuntimeException restoreFailed) {
            switchFailed.addSuppressed(restoreFailed);
          }
        }
        throw switchFailed;
      } finally {
        // Flush the batched mempool prune on success; a no-op after a rolled-back failed apply. A
        // close failure escapes to the caller. At this point the store and every applied sink are
        // already on the new branch, so the committed header state must remain there too; rolling
        // only headers back would create an old-header/new-ledger split. A real readiness sink
        // withholds or clears readiness on its own failed close.
        // A throw above leaves APPLY or COMMIT open; begin() charges it up to here.
        if (t != null) {
          t.begin(AdoptionPhaseTimers.Phase.END_BATCH);
        }
        try {
          sink.endReorgBatch();
        } catch (RuntimeException closeFailed) {
          // ZD163: the close failure still leaves the call (pinned), but the in-flight rejection
          // or switch failure it replaces is kept for forensics as a suppressed exception.
          if (inFlight != null && inFlight != closeFailed) {
            closeFailed.addSuppressed(
                inFlight instanceof BranchBlockRejected rejected
                    ? rejected.block.cause()
                    : inFlight);
          }
          throw closeFailed;
        }
        if (t != null) {
          t.end(AdoptionPhaseTimers.Phase.END_BATCH);
        }
      }
    } else {
      boolean commitAttempted = true;
      try {
        beforeReadinessPublish.run();
      } catch (RuntimeException commitFailed) {
        if (commitAttempted) {
          try {
            restoreConsensusState.run();
          } catch (RuntimeException restoreFailed) {
            commitFailed.addSuppressed(restoreFailed);
          }
        }
        throw commitFailed;
      }
      // No sinks to fold: the commit above IS the adoption; same event, same rule.
      if (traceAdoption) {
        emitAdoptionEvent(newBranch, displacedChain);
      }
    }
    return true;
  }

  /**
   * Round 11 item 2: one locli line for a switch the fold committed, for the branch tip:
   * {@code AddedToCurrentChain} when the switch displaced nothing, {@code SwitchedToAFork}
   * otherwise (same {@code hex@slot} payload the follower used to emit post-hoc) — like
   * upstream, whose {@code ChainSel.switchTo} classifies by {@code getRollback chainDiff > 0}.
   * Both paths capture displacement under the store monitor. An empty branch and a refused
   * switch emit nothing.
   */
  private void emitAdoptionEvent(List<ForkBlock> newBranch, boolean displacedChain) {
    if (newBranch.isEmpty()) {
      return;
    }
    ForkBlock tip = newBranch.get(newBranch.size() - 1);
    String newtip = LocliTraceHookup.hex(tip.stored().hash()) + "@" + tip.stored().slotNo();
    LocliTraceHookup.emit(
        () ->
            displacedChain
                ? TraceEvents.switchedToAFork(newtip)
                : TraceEvents.addedToCurrentChain(newtip));
  }

  /**
   * P3 — roll the chain store back to {@code targetHash}, or fail LOUD. {@link ChainDb#rollbackTo}
   * returns {@code false} when the target is outside the volatile fragment or the roll would exceed
   * {@code k}; the store is then left LEADING the derived sinks, which a later adoption turns into
   * a silent gap-skip (σ-drift #35). That is never something to log as done.
   */
  private void rollChainBackOrFail(
      byte[] targetHash, LedgerPoint targetPoint, RuntimeException cause) {
    try {
      if (chainDb.rollbackTo(targetHash)) {
        return;
      }
    } catch (RuntimeException | Error restoreFailed) {
      if (restoreFailed != cause) {
        cause.addSuppressed(restoreFailed);
      }
      NodeFatal.fail(Thread.currentThread().getName() + " (reorg chain restoration)", cause);
      throw cause;
    }
    long tipSlot = -1L;
    try {
      tipSlot = chainDb.tip().map(b -> b.slotNo()).orElse(-1L);
    } catch (RuntimeException | Error tipFailed) {
      // Diagnostics must not bypass the fatal restoration path or hide the original failure.
      if (tipFailed != cause) {
        cause.addSuppressed(tipFailed);
      }
    }
    String message =
        "chain store rollback to slot "
            + (targetPoint != null ? targetPoint.slot() : -1L)
            + " was REFUSED (target outside the volatile fragment, or deeper than k); the store is"
            + " left at slot "
            + tipSlot
            + " LEADING the derived sinks — a later adoption would gap-skip the unapplied blocks"
            + " (σ-drift #35). A resume realign is required to converge.";
    ChainRollbackRefusedException refused = new ChainRollbackRefusedException(message, cause);
    NodeFatal.fail(Thread.currentThread().getName() + " (reorg chain restoration)", refused);
    throw refused;
  }

  /**
   * Safety valve on the heal walk: the gap is normally a handful of blocks (the tip(s) bean just
   * forged between two adoptions); anything approaching the security parameter indicates a
   * different inconsistency and is bannered rather than silently ground through.
   */
  private static final int MAX_HEAL_BLOCKS = 4_320;

  /**
   * WP11 — apply the local-chain blocks the sinks never saw, in order, up to (and including) the
   * common ancestor of the branch being adopted. These are blocks that reached the {@link ChainDb}
   * without a sink apply — in practice bean's own forged blocks (the {@code ForgeLoop} appends; the
   * forge path has no sink). Walks the current chain forward from the sink's {@code appliedPoint}
   * via {@link ChainDb#next}; each applied block advances every stateful sink (idempotently — the
   * per-sink slot guards make a re-delivery a no-op). A walk that cannot make progress (the applied
   * point is not on this chain — e.g. a snapshot base point) banners the residual gap instead of
   * wedging; the branch apply below still proceeds.
   */
  private void healUnappliedLocalBlocks(LedgerPoint commonAncestorPoint) {
    healUnappliedLocalBlocks(commonAncestorPoint, MAX_HEAL_BLOCKS);
  }

  /** As above with an explicit walk cap (package-private so the cap exit is testable). */
  void healUnappliedLocalBlocks(LedgerPoint commonAncestorPoint, int maxHealBlocks) {
    if (commonAncestorPoint == null) {
      return; // bootstrap extend — the sinks sit at the snapshot/seed, nothing local above them
    }
    LedgerPoint applied = sink.appliedPoint().orElse(null);
    if (applied == null || applied.slot() >= commonAncestorPoint.slot()) {
      return; // sinks at/above the ancestor — the normal lockstep case (or a genuine rollback)
    }
    LedgerPoint healedPoint = applied;
    byte[] at = applied.hash();
    int healed = 0;
    boolean capped = false;
    while (true) {
      var next = chainDb.next(at);
      if (next.isEmpty()) {
        break; // applied point not on this chain (seed/base) — leave the residue to realign
      }
      var b = next.get();
      if (b.slotNo() > commonAncestorPoint.slot()) {
        break; // past the ancestor — the branch apply covers everything above it
      }
      if (healed >= maxHealBlocks) {
        capped = true; // blocks at/below the ancestor remain unapplied: bannered below
        break;
      }
      LedgerPoint beforeApply = healedPoint;
      try {
        sink.applyBlock(new LedgerPoint(b.slotNo(), b.hash()), b.body());
      } catch (RuntimeException applyFailed) {
        // A sink may mutate before throwing. Rewind to the last completely healed block;
        // failed compensation must reach the outer fatal guard even for non-storage faults.
        try {
          sink.rollbackTo(beforeApply);
        } catch (RuntimeException | Error rollbackFailed) {
          if (rollbackFailed != applyFailed) {
            applyFailed.addSuppressed(rollbackFailed);
          } else {
            NodeFatal.fail(Thread.currentThread().getName() + " (reorg heal recovery)", applyFailed);
          }
        }
        throw applyFailed;
      }
      healedPoint = new LedgerPoint(b.slotNo(), b.hash());
      healed++;
      at = b.hash();
    }
    if (capped) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠️ [reorg] heal walk hit its %d-block safety cap (sink slot %d → ancestor slot %d)"
                  + " with local blocks still unapplied below the ancestor — NOT healed; the derived"
                  + " views lag until a resume realign (WP11)",
              maxHealBlocks, applied.slot(), commonAncestorPoint.slot()));
    } else if (healed > 0) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "[reorg] healed %d unapplied local block(s) (sink slot %d → ancestor slot %d) — a"
                  + " forged block reaches the sinks at the next adoption (WP11)",
              healed, applied.slot(), commonAncestorPoint.slot()));
    } else {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠️ [reorg] sink applied point (slot %d) trails the adoption ancestor (slot %d) but"
                  + " no local chain window could be applied — the derived views may lag until a"
                  + " resume realign (WP11)",
              applied.slot(), commonAncestorPoint.slot()));
    }
  }
}
