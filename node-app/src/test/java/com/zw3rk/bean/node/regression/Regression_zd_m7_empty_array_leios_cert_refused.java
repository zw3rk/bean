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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import com.zw3rk.bean.node.leios.LeiosCertValidationException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression (M7): a ranking block whose {@code leios_certificate} is the empty array {@code []}
 * ({@code 0x80}). Upstream reads the slot with {@code decodeNullStrictMaybe decCBOR}, and the
 * {@code LeiosCert} decoder is a {@code decodeRecordNamed "LeiosCert" (const 2)} that refuses an
 * empty array (cardano-ledger {@code 9df9f98c} {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:721-723}), so a stock
 * node refuses the block. bean read {@code []} as "no certificate" and folded the block as an
 * ordinary one. A live fold sink (structural posture on) now refuses it whatever the header's
 * {@code leios_certified} bit says, and never folds it.
 */
final class Regression_zd_m7_empty_array_leios_cert_refused {

  private static final byte[] EMPTY_ARRAY = {(byte) 0x80};

  /** (-) leios_certified=false with [] in the body: refused, not folded as a no-cert block. */
  @Test
  void anUncertifiedBlockCarryingAnEmptyArrayCertificateIsRefused() {
    Rec rec = new Rec();
    EbFoldingBlockSink sink = liveSink(rec);
    SyntheticLeiosBlocks.Built blk = block(false);
    LeiosCertValidationException e =
        assertThrows(
            LeiosCertValidationException.class,
            () -> sink.applyBlock(new LedgerPoint(100L, blk.headerHash()), blk.block()));
    assertTrue(e.getMessage().contains("leios_cert = []"), e.getMessage());
    assertTrue(rec.applied.isEmpty(), "a block upstream cannot decode is never folded");
    assertEquals(1, sink.certObservation().malformedCount());
  }

  /** (-) leios_certified=true with [] in the body: refused as the empty array, not verified. */
  @Test
  void aCertifiedBlockCarryingAnEmptyArrayCertificateIsRefused() {
    Rec rec = new Rec();
    EbFoldingBlockSink sink = liveSink(rec);
    SyntheticLeiosBlocks.Built blk = block(true);
    LeiosCertValidationException e =
        assertThrows(
            LeiosCertValidationException.class,
            () -> sink.applyBlock(new LedgerPoint(100L, blk.headerHash()), blk.block()));
    assertTrue(e.getMessage().contains("leios_cert = []"), e.getMessage());
    assertTrue(rec.applied.isEmpty());
  }

  /** (-) The block view reads the [] slot as a present certificate, byte for byte. */
  @Test
  void theBlockViewReadsTheEmptyArrayAsPresent() {
    assertArrayEquals(
        EMPTY_ARRAY, DijkstraBlock.extractLeiosCert(block(false).block()).orElseThrow());
  }

  /** (+) The same block with a nil certificate is an ordinary block: folded, nothing malformed. */
  @Test
  void theSameBlockWithANilCertificateIsFolded() {
    Rec rec = new Rec();
    EbFoldingBlockSink sink = liveSink(rec);
    SyntheticLeiosBlocks.Built blk =
        SyntheticLeiosBlocks.v2Block(1, 100, filled(32, 0x01), null, false, null, List.of());
    assertTrue(DijkstraBlock.extractLeiosCert(blk.block()).isEmpty());
    sink.applyBlock(new LedgerPoint(100L, blk.headerHash()), blk.block());
    assertEquals(1, rec.applied.size());
    assertEquals(0, sink.certObservation().malformedCount());
  }

  private static SyntheticLeiosBlocks.Built block(boolean certified) {
    return SyntheticLeiosBlocks.v2Block(
        1, 100, filled(32, 0x01), null, certified, EMPTY_ARRAY, List.of());
  }

  private static EbFoldingBlockSink liveSink(Rec rec) {
    EbFoldingBlockSink sink = new EbFoldingBlockSink(rec, (slot, eb) -> Optional.empty());
    sink.setCertStructuralEnforce(EbFoldingBlockSink.liveStructuralEnforce());
    return sink;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final class Rec implements BlockSink {
    final List<LedgerPoint> applied = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      applied.removeIf(p -> p.slot() > point.slot());
    }
  }
}
