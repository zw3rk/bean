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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import java.util.Optional;

/**
 * A {@link BlockSink} decorator that folds every replayed block's header into the single-peer
 * Praos {@link HeaderMonitor} — in chain order, on the boot-time replay thread — so the
 * monitor's evolving/candidate nonce witnesses the randomness freeze from local disk instead of
 * only seeing post-boot live headers.
 *
 * <p>Without this a boot from a pre-freeze snapshot after the freeze leaves the candidate at its
 * snapshot value forever: the next epoch nonce η is wrong, the follow VRF-rejects the canonical
 * first block of the next epoch (enforce wedge), and every schedule derived from it is wrong.
 * The fold itself is validation-free ({@link HeaderMonitor#foldReplayedHeader}): disk-settled
 * headers were validated when first followed, the same trust the ledger replay extends to them.
 *
 * <p>A {@code null} monitor disables the fold (the decorator is a pure pass-through) for sinks
 * that never serve nonce-derived queries.
 */
final class NonceFoldSink implements BlockSink {

  private final BlockSink delegate;
  private final HeaderMonitor monitor;

  NonceFoldSink(BlockSink delegate, HeaderMonitor monitor) {
    this.delegate = delegate;
    this.monitor = monitor;
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    delegate.applyBlock(point, rawBlock);
    foldRawBlock(rawBlock);
  }

  @Override
  public void applyBlock(
      LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    delegate.applyBlock(point, rawBlock, endorserBlockTxBodies);
    foldRawBlock(rawBlock);
  }

  /**
   * The serial-replay seam ({@code SettledSinkReplay} folds {@code applyBlock} directly, with no
   * precomputed view): decode the block's first CBOR item — the header — and fold it. The inner
   * sink already applied (and decoded) the same bytes, so a header <em>it</em> accepted must
   * decode here too; anything else fails the boot closed instead of advancing the ledger past
   * the nonce. Conway-shaped only: a Dijkstra block on the serial fallback path refuses loudly
   * (the default parallel driver carries both eras in its precomputed view).
   */
  private void foldRawBlock(byte[] rawBlock) {
    if (monitor == null) {
      return;
    }
    final byte[] headerCbor;
    try {
      // The block is [header, bodies, witnesses, aux]; the header is its first item.
      CborReader reader = new CborReader(MemorySegment.ofArray(rawBlock));
      reader.readArrayHeader();
      headerCbor = reader.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      monitor.foldReplayedHeader(BlockHeader.decodeConway(headerCbor));
    } catch (RuntimeException undecodable) {
      throw new IllegalStateException(
          "replay cannot fold a block whose header does not decode as Conway —"
              + " refusing to advance the ledger past the nonce",
          undecodable);
    }
  }

  @Override
  public void applyCertifiedBlock(
      LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
    delegate.applyCertifiedBlock(point, rawBlock, certifiedClosure);
  }

  /**
   * The fast-restart replay seam: the inner sink folds first, so a block the ledger refuses never
   * advances the nonce past the sink; the header fold then runs on the same ordered thread. The
   * replay calls this in chain order before the network follow starts — never concurrent with
   * the follow thread, matching the monitor's thread confinement.
   *
   * <p>Every applied block folds or fails the boot closed: a precomputed view carries its decoded
   * header, otherwise the header is decoded from the block bytes (the re-decode carrier path).
   * Skipping an applied block instead would leave the nonce behind the ledger — the exact hole
   * this sink closes.
   */
  @Override
  public void applyDecoded(PreDecodedBlock pre) {
    delegate.applyDecoded(pre);
    if (monitor == null) {
      return;
    }
    BlockView view = pre.view();
    if (view != null && view.isParsed() && view.header() != null) {
      monitor.foldReplayedHeader(view.header());
      return;
    }
    foldRawBlock(pre.rawBlock());
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    delegate.rollbackTo(point);
    if (monitor == null) {
      return;
    }
    if (!monitor.rollbackTo(point)) {
      throw new IllegalStateException(
          "replay sink rolled back past the header monitor's retained history at slot "
              + point.slot()
              + " — refusing to leave η ahead of the ledger");
    }
  }

  @Override
  public void beginReorgBatch() {
    delegate.beginReorgBatch();
  }

  @Override
  public void endReorgBatch() {
    delegate.endReorgBatch();
  }

  @Override
  public AdoptionScope adoptionScope() {
    return delegate.adoptionScope();
  }

  @Override
  public Optional<LedgerPoint> appliedPoint() {
    return delegate.appliedPoint();
  }
}
