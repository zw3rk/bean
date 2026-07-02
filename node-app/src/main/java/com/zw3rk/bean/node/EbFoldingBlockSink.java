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
import java.util.List;
import java.util.Optional;
import java.util.function.LongFunction;

/**
 * B3.4b (lode/plan/leios-block-adoption-milestone.md) — the fold-at-adoption seam for Linear Leios.
 * Decorates a UTxO {@link BlockSink} so that when the follow loop adopts a ranking block, this sink
 * resolves the transaction bodies of the Endorser Block(s) that RB anchors (fetched + retained by
 * {@link com.zw3rk.bean.node.leios.LeiosProducerService}, keyed by the EB's announce slot) and
 * folds them into the delegate via {@link BlockSink#applyBlock(LedgerPoint, byte[], List)} — so an
 * EB-carried spend is applied and the producer's UTxO is complete on a Leios net (else it forges
 * double-spends, the {@code from-genesis-utxo-eb-gap} defect).
 *
 * <p>When no EB txs are known for the block's slot (a non-Leios net, or an RB that anchors no EB) it
 * delegates the plain 2-arg {@link BlockSink#applyBlock(LedgerPoint, byte[])} — so it is inert and
 * behaviour-preserving off the Leios path. All other {@link BlockSink} operations (rollback, applied
 * point, realign, and a pre-resolved 3-arg apply) pass straight through, so the delegate's resume /
 * reorg invariants are untouched.
 *
 * <p>This is an independent decorator: it composes freely with any other follow-sink wrapper (e.g. a
 * mempool-prune sink) around the same underlying UTxO sink.
 *
 * <p><b>EB↔RB association.</b> An RB anchors an EB announced at the same slot; the source is keyed by
 * that announce slot ({@code slot → EB tx bodies}). This is the pre-CDDL-freeze seam — the header's
 * {@code announced_eb} field is not yet decoded (M8.1, gated on the freeze); when it is, association
 * can move to the header hash. See the milestone plan, B3.4b.
 */
public final class EbFoldingBlockSink implements BlockSink {

  private final BlockSink delegate;
  private final LongFunction<Optional<List<byte[]>>> ebTxsForSlot;

  /**
   * @param delegate the underlying UTxO sink (its 3-arg {@code applyBlock} must fold EB txs)
   * @param ebTxsForSlot resolves a block slot to the retained EB tx bodies, if any
   */
  public EbFoldingBlockSink(BlockSink delegate, LongFunction<Optional<List<byte[]>>> ebTxsForSlot) {
    this.delegate = delegate;
    this.ebTxsForSlot = ebTxsForSlot;
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    List<byte[]> ebTxs = ebTxsForSlot.apply(point.slot()).orElse(List.of());
    if (ebTxs.isEmpty()) {
      delegate.applyBlock(point, rawBlock); // no EB anchored here (or non-Leios) — RB-only
    } else {
      delegate.applyBlock(point, rawBlock, ebTxs); // fold the anchored EB's spends too
    }
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    delegate.applyBlock(point, rawBlock, endorserBlockTxBodies); // already resolved — pass through
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    delegate.rollbackTo(point);
  }

  @Override
  public Optional<LedgerPoint> appliedPoint() {
    return delegate.appliedPoint();
  }

  @Override
  public boolean realignTo(LedgerPoint resumePoint) {
    return delegate.realignTo(resumePoint);
  }
}
