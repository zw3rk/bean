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
import com.zw3rk.bean.storage.ChainDb;
import java.util.List;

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
 * <p>The branch's blocks must already be fetched and validated — the coordinator does not fetch or
 * re-validate; it commits a decision. {@code sink} may be {@code null} (persist-only follow), in
 * which case only the storage switches.
 */
public final class ReorgCoordinator {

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
    return reorg(commonAncestorHash, commonAncestorPoint, newBranch, false);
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
    // σ-drift instrumentation (#35): a real rollback (the prior tip leads the common ancestor) is
    // the only follow-path event that can drop derived state. Log its depth so a watched-pool stake
    // drop can be correlated with the exact reorg that caused it. Extensions (depth 0) are silent.
    long priorTipSlot = chainDb.tip().map(b -> b.slotNo()).orElse(-1L);
    List<ChainDb.Block> stored = newBranch.stream().map(ForkBlock::stored).toList();
    if (!chainDb.switchToFork(commonAncestorHash, stored, allowDeepRollback)) {
      return false; // refused: chain (and therefore derived state) untouched
    }
    if (commonAncestorPoint != null && priorTipSlot > commonAncestorPoint.slot()) {
      System.out.printf(
          "[reorg] rollback depth=%d (tip slot %d → ancestor slot %d), +%d new block(s)%n",
          priorTipSlot - commonAncestorPoint.slot(),
          priorTipSlot,
          commonAncestorPoint.slot(),
          newBranch.size());
    }
    if (sink != null) {
      if (commonAncestorPoint != null) {
        sink.rollbackTo(commonAncestorPoint); // null ⇒ bootstrap extend (sinks are at the snapshot)
      }
      for (int i = 0; i < newBranch.size(); i++) {
        ReorgCoordinator.ForkBlock fb = newBranch.get(i);
        try {
          sink.applyBlock(fb.point(), fb.rawBlock());
        } catch (RuntimeException applyFailed) {
          // INVARIANT (matching NodeFollower#persistFollowedBlock): the chain store must never lead
          // the derived sinks. The follow sink is a CompositeBlockSink applied in order
          // (UTxO → LedgerDb → governance → … → LedgerStateTracker LAST); a sink that throws
          // mid-branch leaves the chainDb advanced (switchToFork already ran) while the sinks after
          // it — crucially the LedgerStateTracker — never apply this block. A LATER adoption then
          // computes its common ancestor from the (advanced) chainDb and GAP-SKIPS the unapplied
          // blocks via the per-sink idempotency guard, so e.g. a pool registration's putPool is
          // dropped and the pool falls out of the leader distribution (σ-drift #35;
          // MultiPeerFollower
          // swallows the throw as a peer disconnect, so the gap is silent). Roll BOTH the sinks and
          // the chain store back to the last fully-applied block so the failed block is re-fetched
          // +
          // re-applied next adoption instead of being skipped, then rethrow.
          LedgerPoint backPoint = i == 0 ? commonAncestorPoint : newBranch.get(i - 1).point();
          if (backPoint != null) {
            sink.rollbackTo(backPoint);
          }
          byte[] backHash = i == 0 ? commonAncestorHash : newBranch.get(i - 1).stored().hash();
          chainDb.rollbackTo(backHash);
          System.err.printf(
              "[reorg] sink apply FAILED at slot %d (block %d/%d) — rolled chain+sinks back to slot"
                  + " %d to avoid a silent gap-skip (σ-drift #35): %s%n",
              fb.point().slot(),
              i + 1,
              newBranch.size(),
              backPoint != null ? backPoint.slot() : -1L,
              applyFailed);
          // The message alone hides WHERE a sink threw (e.g. an era-shape codec that indexes a
          // segment past a non-segregated body). Emit the full stack trace so a live apply failure
          // pins the exact file:line without a rebuild (#184).
          applyFailed.printStackTrace(System.err);
          throw applyFailed;
        }
      }
    }
    return true;
  }
}
