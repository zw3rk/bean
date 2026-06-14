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
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.List;
import java.util.Optional;

/**
 * The concrete {@link ChainSelection.ReorgExecutor}: turns a decided switch into the real
 * fetch-bodies → {@link ChainDb#switchToFork} → roll-and-reapply-sinks sequence, via the {@link
 * ReorgCoordinator} (Stage D1 wiring; the multi-peer stage E reuses it). The header-only branch's
 * bodies are fetched on demand (fetch-on-select, Stage C2) through an injected {@link
 * BranchBuilder} — BlockFetch in production, a stub in tests.
 *
 * <p>Outcome mapping: the common ancestor must still be in the chain store (else the intersection
 * has settled past {@code k} → {@link ChainSelection.Outcome#REJECTED_TOO_DEEP}); bodies that
 * cannot be fetched yield {@link ChainSelection.Outcome#CANNOT_FETCH} (retry later, chain
 * untouched); a coordinator that refuses the switch (a {@code >k} reorg caught by {@code
 * switchToFork}) also yields {@code REJECTED_TOO_DEEP}.
 */
public final class ChainDbReorgExecutor implements ChainSelection.ReorgExecutor {

  /** Fetches the bodies for {@code headers} (oldest-first) and bundles them for the reorg. */
  @FunctionalInterface
  public interface BranchBuilder {
    /** The fork blocks for the headers, or empty if any body could not be fetched. */
    Optional<List<ReorgCoordinator.ForkBlock>> build(List<BlockHeader> headers);
  }

  private final ChainDb chainDb;
  private final ReorgCoordinator coordinator;
  private final BranchBuilder branchBuilder;

  public ChainDbReorgExecutor(
      ChainDb chainDb, ReorgCoordinator coordinator, BranchBuilder branchBuilder) {
    this.chainDb = chainDb;
    this.coordinator = coordinator;
    this.branchBuilder = branchBuilder;
  }

  @Override
  public ChainSelection.Outcome execute(byte[] commonAncestorHash, List<BlockHeader> branch) {
    Optional<StoredBlock> ancestor = chainDb.get(commonAncestorHash);
    if (ancestor.isEmpty()) {
      // The intersection is no longer in our store — it settled past k. A reorg here is too deep.
      return ChainSelection.Outcome.REJECTED_TOO_DEEP;
    }
    Optional<List<ReorgCoordinator.ForkBlock>> built = branchBuilder.build(branch);
    if (built.isEmpty()) {
      return ChainSelection.Outcome.CANNOT_FETCH; // bodies unavailable; leave the chain as-is
    }
    LedgerPoint ancestorPoint = new LedgerPoint(ancestor.get().slotNo(), commonAncestorHash);
    boolean switched = coordinator.reorg(commonAncestorHash, ancestorPoint, built.get());
    return switched ? ChainSelection.Outcome.SWITCHED : ChainSelection.Outcome.REJECTED_TOO_DEEP;
  }
}
