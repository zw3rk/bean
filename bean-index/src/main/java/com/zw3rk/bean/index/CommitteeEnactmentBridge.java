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
package com.zw3rk.bean.index;

import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;

/**
 * Task&nbsp;#80 (COV-R4): the single-fold-thread bridge that carries an epoch boundary's
 * <em>enacted committee actions</em> from the {@link LedgerAccountingProjection}'s RATIFY/ENACT
 * computation to the {@link CommitteeStateTracker}'s fold of the <b>same</b> block — the index-side
 * counterpart of how {@code node-app}'s {@code RatifyMonitor} makes the enacted set ready before
 * the ledger tracker applies that block.
 *
 * <p><b>Why a bridge, not a direct call.</b> The two folds are independent bus subscribers. The
 * accounting projection subscribes <em>before</em> the committee tracker (see {@code
 * BeanIndexMain.assembleRuntimeProjections}), so for each rolled-forward block the projection's
 * boundary computation runs first and {@linkplain #accept stashes} the block's enacted {@link
 * GovAction.UpdateCommittee} / {@link GovAction.NoConfidence} actions; the committee subscriber
 * then {@linkplain #take takes} them for that exact block and folds them through {@code
 * CommitteeStateTracker.apply(block, enactedActions)} — a single {@code apply} call, so the tracker
 * journals the change once and its {@code snapshotForUndo} reverts it on a reorg across the
 * boundary. The projection cannot call the tracker directly: the tracker still folds every block
 * itself, so a direct enact would double-apply (and break monotonicity).
 *
 * <p><b>State &amp; lifetime.</b> A tiny point→actions map. The projection stashes only at boundary
 * blocks (under enforce; an empty list under monitor) and the committee subscriber consumes every
 * block's entry synchronously within the same {@code bus.publish} call, so at most one point is
 * pending at a time. {@link #accept} <em>merges</em> in enactment order to tolerate the rare block
 * that crosses more than one epoch boundary (the sink fires once per boundary for the same point).
 *
 * <p><b>Thread confinement.</b> Both {@link #accept} (the sink, invoked inside the projection's
 * fold) and {@link #take} (invoked inside the committee subscriber) run on the single index-writer
 * thread that drives the {@link com.zw3rk.bean.index.ingest.ChainEventBus ChainEventBus}, so
 * the plain {@link HashMap} needs no synchronization — the same discipline as the trackers it
 * bridges.
 */
public final class CommitteeEnactmentBridge implements BiConsumer<IndexPoint, List<GovAction>> {

  /** Boundary block point → the enacted committee actions to fold at that block (empty allowed). */
  private final Map<IndexPoint, List<GovAction>> pending = new HashMap<>();

  /**
   * Stash the enacted committee actions for {@code boundaryBlock} (the sink the projection
   * invokes). Merges in enactment order if the same block crosses more than one epoch boundary.
   */
  @Override
  public void accept(IndexPoint boundaryBlock, List<GovAction> enactedActions) {
    Objects.requireNonNull(boundaryBlock, "boundaryBlock");
    Objects.requireNonNull(enactedActions, "enactedActions");
    pending.merge(
        boundaryBlock,
        List.copyOf(enactedActions),
        (existing, added) -> {
          List<GovAction> merged = new ArrayList<>(existing);
          merged.addAll(added);
          return List.copyOf(merged);
        });
  }

  /**
   * Remove and return the enacted committee actions stashed for {@code boundaryBlock}, or an empty
   * list when none were stashed. Called by the committee subscriber for <em>every</em>
   * rolled-forward block — a non-boundary block (never stashed) folds with no enacted actions — and
   * consuming the entry guarantees each set is applied at most once.
   */
  public List<GovAction> take(IndexPoint boundaryBlock) {
    Objects.requireNonNull(boundaryBlock, "boundaryBlock");
    List<GovAction> actions = pending.remove(boundaryBlock);
    return actions == null ? List.of() : actions;
  }

  /** Whether any block's enacted actions are still pending (diagnostic / test aid). */
  public boolean isEmpty() {
    return pending.isEmpty();
  }
}
