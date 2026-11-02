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
package com.zw3rk.bean.node.egress;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.mux.EgressFresh;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.function.LongUnaryOperator;

/**
 * The adoption half of the egress credit source: every block the follow (or our own forge, through
 * the local-adoption coordinator) adopts adds its size and its announced EB's size to {@link
 * EgressFresh}, once and while fresh, and re-sizes {@code freshMax} from the parameters of the
 * block's epoch. ouroboros-consensus does the same from its {@code NodeKernel.freshBytes} watcher
 * ({@code ouroboros-consensus-diffusion/.../NodeKernel.hs:671-695} at {@code 2416493b}).
 *
 * <p>A pure observer: it forwards every call unchanged and never throws (a block it cannot read
 * refills nothing).
 */
public final class EgressFreshBlockSink implements BlockSink {

  private final BlockSink delegate;
  private final EgressFresh fresh;
  private final LongUnaryOperator onsetMillis;
  private final LongUnaryOperator freshMaxAtSlot;
  private final LongSupplier nowMillis;

  /**
   * @param onsetMillis a slot's wall-clock onset (POSIX ms), or a negative value when unknown
   * @param freshMaxAtSlot the most one announcement can carry under that slot's parameters
   */
  public EgressFreshBlockSink(
      BlockSink delegate,
      EgressFresh fresh,
      LongUnaryOperator onsetMillis,
      LongUnaryOperator freshMaxAtSlot,
      LongSupplier nowMillis) {
    this.delegate = delegate;
    this.fresh = fresh;
    this.onsetMillis = onsetMillis;
    this.freshMaxAtSlot = freshMaxAtSlot;
    this.nowMillis = nowMillis;
  }

  /**
   * Wrap {@code sink} when a scheduled egress policy is installed; otherwise return it. Every slot
   * up to {@code tipSlot} (the chain tip at boot) counts as considered, so a restart refills
   * nothing.
   */
  public static BlockSink wrapIfScheduled(
      BlockSink sink,
      LongUnaryOperator onsetMillis,
      LongUnaryOperator freshMaxAtSlot,
      long tipSlot) {
    EgressFresh f = EgressWiring.installedFresh();
    if (sink == null || f == null) {
      return sink;
    }
    f.considerUpTo(tipSlot);
    return new EgressFreshBlockSink(
        sink, f, onsetMillis, freshMaxAtSlot, System::currentTimeMillis);
  }

  /**
   * The closure half of the credit: an EB closure first held in {@code store} (fetched, or forged
   * into it) adds its bytes while its announcement is fresh ({@code LeiosDemoLogic.hs:1112-1132}).
   * Returns whether the hook was installed (only with a scheduled policy).
   */
  public static boolean attachClosures(
      com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore store,
      LongUnaryOperator onsetMillis,
      LongSupplier nowMillis) {
    EgressFresh f = EgressWiring.installedFresh();
    if (store == null || f == null) {
      return false;
    }
    store.onClosureFirstHeld(
        (point, bytes) -> {
          long at = onsetMillis.applyAsLong(point.slot());
          f.addClosure(bytes, at < 0 ? 0 : nowMillis.getAsLong() - at, false);
        });
    return true;
  }

  /** Observe one adopted block. */
  void observe(LedgerPoint point, byte[] rawBlock) {
    try {
      long slot = point.slot();
      fresh.setFreshMax(freshMaxAtSlot.applyAsLong(slot));
      long onset = onsetMillis.applyAsLong(slot);
      long age = onset < 0 ? 0 : nowMillis.getAsLong() - onset;
      if (age > EgressFresh.WINDOW_MILLIS) {
        fresh.addAdopted(slot, age, 0, 0); // catch-up: considered, refills nothing
        return;
      }
      fresh.addAdopted(slot, age, rawBlock.length, announcedEbSize(rawBlock));
    } catch (RuntimeException ignored) {
      // a block we cannot read refills nothing; the fold below is unaffected
    }
  }

  /** The size the header's {@code leios_announcement} announces, or 0 when it announces none. */
  static long announcedEbSize(byte[] rawBlock) {
    BlockView view = BlockView.decodeHeaderOnly(rawBlock);
    if (!view.isDijkstra()) {
      return 0;
    }
    Optional<byte[]> ann = PraosHeader.decode(view.headerCbor()).leiosAnnouncement();
    if (ann.isEmpty()) {
      return 0;
    }
    // leios_announcement = [announced_eb(hash32), announced_eb_size(uint32)]
    CborReader r = new CborReader(MemorySegment.ofArray(ann.get()));
    r.readArrayHeader();
    r.readByteString();
    return r.readUInt();
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    delegate.applyBlock(point, rawBlock);
    observe(point, rawBlock);
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    delegate.applyBlock(point, rawBlock, endorserBlockTxBodies);
    observe(point, rawBlock);
  }

  @Override
  public void applyCertifiedBlock(
      LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
    delegate.applyCertifiedBlock(point, rawBlock, certifiedClosure);
    observe(point, rawBlock);
  }

  @Override
  public void applyDecoded(PreDecodedBlock pre) {
    delegate.applyDecoded(pre);
    observe(pre.point(), pre.rawBlock());
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    delegate.rollbackTo(point);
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

  @Override
  public boolean realignTo(LedgerPoint resumePoint) {
    return delegate.realignTo(resumePoint);
  }
}
