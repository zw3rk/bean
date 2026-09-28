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
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.List;
import java.util.Optional;

/**
 * Snapshots the ratify pulser, then folds governance. Upstream runs TICK before BBODY, so the
 * freeze for the epoch this block enters must not include the block. Stake is not read here: the
 * UTxO sink has already folded the block, and the ledger mark is not frozen until the tracker
 * ticks.
 */
final class PreFoldGovernanceSink implements BlockSink {

  private final RatifyMonitor monitor;
  private final BlockSink governance;

  PreFoldGovernanceSink(RatifyMonitor monitor, BlockSink governance) {
    this.monitor = monitor;
    this.governance = governance;
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    monitor.captureGovernanceBeforeCrossingBlock(point);
    governance.applyBlock(point, rawBlock);
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    monitor.captureGovernanceBeforeCrossingBlock(point);
    governance.applyBlock(point, rawBlock, endorserBlockTxBodies);
  }

  @Override
  public void applyCertifiedBlock(
      LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
    monitor.captureGovernanceBeforeCrossingBlock(point);
    governance.applyCertifiedBlock(point, rawBlock, certifiedClosure);
  }

  @Override
  public void applyDecoded(PreDecodedBlock pre) {
    monitor.captureGovernanceBeforeCrossingBlock(pre.point());
    governance.applyDecoded(pre);
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    governance.rollbackTo(point);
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
  public void beginReorgBatch() {
    governance.beginReorgBatch();
  }

  @Override
  public void endReorgBatch() {
    governance.endReorgBatch();
  }
}
