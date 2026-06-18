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
    // σ-drift instrumentation (#35): a real rollback (the prior tip leads the common ancestor) is
    // the only follow-path event that can drop derived state. Log its depth so a watched-pool stake
    // drop can be correlated with the exact reorg that caused it. Extensions (depth 0) are silent.
    long priorTipSlot = chainDb.tip().map(b -> b.slotNo()).orElse(-1L);
    List<ChainDb.Block> stored = newBranch.stream().map(ForkBlock::stored).toList();
    if (!chainDb.switchToFork(commonAncestorHash, stored)) {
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
      for (ForkBlock fb : newBranch) {
        sink.applyBlock(fb.point(), fb.rawBlock());
      }
    }
    return true;
  }
}
