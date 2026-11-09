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
package com.zw3rk.bean.node.bench;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * A transparent {@link BlockSink} decorator that tells the harness when a block application has
 * crossed an epoch boundary or the candidate-nonce freeze slot of an epoch, so a digest can be
 * taken right there (plan section 5.1: "at every epoch boundary and at the candidate-freeze slot").
 * It never changes the fold. The callback runs after the delegate has applied the block.
 *
 * <p>The freeze slot of epoch {@code e} is the first slot of epoch {@code e + 1} minus the
 * randomness-stabilisation window.
 */
final class BoundarySink implements BlockSink {

  /** What was crossed. */
  record Crossing(String label, LedgerPoint point) {}

  private final BlockSink delegate;
  private final EpochSchedule epochs;
  private final long stabilityWindow;
  private final Consumer<Crossing> onCrossing;
  private final State state;

  /**
   * The epoch and freeze state shared by every wrapper of one run, so a block applied through two
   * sinks (the stage's, then the follower's) is not reported twice.
   */
  static final class State {
    private final Set<Long> frozenEpochs = new HashSet<>();
    private long lastEpoch;

    /**
     * @param startSlot the slot the chain stands at before the first block
     */
    State(EpochSchedule epochs, long startSlot) {
      this.lastEpoch = epochs.epochOf(startSlot);
    }
  }

  BoundarySink(
      BlockSink delegate,
      EpochSchedule epochs,
      long stabilityWindow,
      State state,
      Consumer<Crossing> onCrossing) {
    this.delegate = delegate;
    this.epochs = epochs;
    this.stabilityWindow = stabilityWindow;
    this.onCrossing = onCrossing;
    this.state = state;
  }

  private void observe(LedgerPoint point) {
    long epoch = epochs.epochOf(point.slot());
    if (epoch != state.lastEpoch) {
      state.lastEpoch = epoch;
      onCrossing.accept(new Crossing("boundary.e" + epoch + "@" + point.slot(), point));
    }
    long freeze = epochs.firstSlotOf(epoch + 1) - stabilityWindow;
    if (point.slot() >= freeze && state.frozenEpochs.add(epoch)) {
      onCrossing.accept(new Crossing("freeze.e" + epoch + "@" + point.slot(), point));
    }
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    delegate.applyBlock(point, rawBlock);
    observe(point);
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    delegate.applyBlock(point, rawBlock, endorserBlockTxBodies);
    observe(point);
  }

  @Override
  public void applyDecoded(PreDecodedBlock pre) {
    delegate.applyDecoded(pre);
    observe(pre.point());
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    delegate.rollbackTo(point);
    // The re-applied span must be observed afresh: forget the epoch and the freeze marks that lie
    // beyond the rollback point, or the freeze digest is never retaken (ZD170). Idempotent, so two
    // wrappers over one State may both do it.
    state.lastEpoch = epochs.epochOf(point.slot());
    state.frozenEpochs.removeIf(e -> epochs.firstSlotOf(e + 1) - stabilityWindow > point.slot());
  }

  @Override
  public Optional<LedgerPoint> appliedPoint() {
    return delegate.appliedPoint();
  }

  @Override
  public boolean realignTo(LedgerPoint resumePoint) {
    return delegate.realignTo(resumePoint);
  }

  @Override
  public AdoptionScope adoptionScope() {
    return delegate.adoptionScope();
  }

  @Override
  public void beginReorgBatch() {
    delegate.beginReorgBatch();
  }

  @Override
  public void endReorgBatch() {
    delegate.endReorgBatch();
  }
}
