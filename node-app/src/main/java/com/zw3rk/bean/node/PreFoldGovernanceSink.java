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
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.List;
import java.util.Optional;

/**
 * Snapshots the ratify pulser at the block's epoch tick while governance folds the block. Upstream
 * runs TICK before BBODY, so the freeze for the epoch this block enters must not include the
 * block's own transactions. It must include the closure of an Endorser Block the block certifies:
 * upstream applies that closure to the parent's unticked state, before the tick (WS94, {@link
 * GovernanceTracker#foldAtTick}). When the governance sink is a {@link GovernanceTracker}, or the
 * certified-EB decorator around one, the tracker runs the snapshot between the closure and the
 * block's own transactions; any other sink is snapshotted before it folds anything, as before. With
 * no monitor ({@code null}) there is nothing to snapshot; the tracker places the closure before the
 * tick either way (WS95). Stake is not read here: the UTxO sink has already folded the block, and
 * the ledger mark is not frozen until the tracker ticks.
 */
final class PreFoldGovernanceSink implements BlockSink {

  private final RatifyMonitor monitor;
  private final BlockSink governance;

  /** The tracker behind {@link #governance}, or {@code null} when there is none. */
  private final GovernanceTracker tracker;

  PreFoldGovernanceSink(RatifyMonitor monitor, BlockSink governance) {
    this.monitor = monitor;
    this.governance = governance;
    this.tracker = trackerOf(governance);
  }

  /** The governance tracker {@code sink} folds into: itself, or a certified-EB decorator's. */
  static GovernanceTracker trackerOf(BlockSink sink) {
    if (sink instanceof GovernanceTracker t) {
      return t;
    }
    if (sink instanceof EbFoldingBlockSink eb) {
      return trackerOf(eb.delegate());
    }
    return null;
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    fold(point, () -> governance.applyBlock(point, rawBlock));
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    fold(point, () -> governance.applyBlock(point, rawBlock, endorserBlockTxBodies));
  }

  @Override
  public void applyCertifiedBlock(
      LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
    fold(point, () -> governance.applyCertifiedBlock(point, rawBlock, certifiedClosure));
  }

  @Override
  public void applyDecoded(PreDecodedBlock pre) {
    fold(pre.point(), () -> governance.applyDecoded(pre));
  }

  private void fold(LedgerPoint point, Runnable apply) {
    Runnable capture =
        monitor == null ? () -> {} : () -> monitor.captureGovernanceBeforeCrossingBlock(point);
    if (tracker == null) {
      capture.run();
      apply.run();
    } else {
      tracker.foldAtTick(capture, apply);
    }
  }

  /**
   * Roll governance back, and with it the monitor's pre-block capture of any later block (HC17):
   * the capture ran inside this sink's fold, so a composite that rewinds this sink after a later
   * sink threw must undo it here — the monitor, last in the fan-out, is not rewound then.
   */
  @Override
  public void rollbackTo(LedgerPoint point) {
    try {
      governance.rollbackTo(point);
    } finally {
      if (monitor != null) {
        monitor.rewindPreBlockCapture(point);
      }
    }
  }

  @Override
  public Optional<LedgerPoint> appliedPoint() {
    return governance.appliedPoint();
  }

  @Override
  public boolean realignTo(LedgerPoint resumePoint) {
    return governance.realignTo(resumePoint);
  }

  @Override
  public AdoptionScope adoptionScope() {
    return governance.adoptionScope();
  }

  @Override
  public void beginReorgBatch() {
    governance.beginReorgBatch();
  }

  @Override
  public void endReorgBatch() {
    governance.endReorgBatch();
  }
}
