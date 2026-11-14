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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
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
 * W42-DEV-8-N1, answered at the fold. A CertRB that also carries transactions is the shape {@code
 * EbFoldingBlockSink.observeCertificate} already counts as {@code malformed}. MONITOR (both the
 * structural and, since F5, the certificate switch off) applies it. Either switch refuses it: the
 * structural check as a header/body mismatch, the certificate check (the default, F5) because a
 * block claiming {@code leios_certified} carries no judged certificate. Fetch does not.
 */
final class W42Dev8N1CertRbFoldTest {

  @Test
  void monitorCountsCertPlusTransactionsAndStillAppliesTheBlock() {
    Recording rec = new Recording();
    EbFoldingBlockSink sink = sink(rec);
    sink.setCertStructuralEnforce(false);
    sink.setCertEnforce(false); // F5: MONITOR is both switches off

    SyntheticLeiosBlocks.Built blk = certPlusTransactions();
    sink.applyBlock(new LedgerPoint(100L, blk.headerHash()), blk.block());

    assertEquals(1, sink.certObservation().malformedCount(), sink.certObservation().statusLine());
    assertEquals(1, rec.applied.size(), "MONITOR applies the block");
  }

  @Test
  void structuralEnforceRefusesCertPlusTransactionsAfterCountingIt() {
    Recording rec = new Recording();
    EbFoldingBlockSink sink = sink(rec);
    sink.setCertStructuralEnforce(true);

    SyntheticLeiosBlocks.Built blk = certPlusTransactions();
    LeiosCertValidationException ex =
        assertThrows(
            LeiosCertValidationException.class,
            () -> sink.applyBlock(new LedgerPoint(100L, blk.headerHash()), blk.block()));

    assertTrue(ex.getMessage().contains("certificate XOR transactions"), ex.getMessage());
    assertEquals(1, sink.certObservation().malformedCount(), sink.certObservation().statusLine());
    assertTrue(rec.applied.isEmpty(), "ENFORCE does not apply the block");
  }

  private static EbFoldingBlockSink sink(Recording rec) {
    return new EbFoldingBlockSink(rec, (slot, ebHash) -> Optional.empty());
  }

  /** Header cert bit set, a certificate segment, and one transaction. */
  private static SyntheticLeiosBlocks.Built certPlusTransactions() {
    byte[] empty = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] tx = NonSegregatedBlockBody.transaction(empty, empty, null);
    return SyntheticLeiosBlocks.v2Block(
        1,
        100,
        filled(32, 0x01),
        null,
        true,
        SyntheticLeiosBlocks.wellFormedCertificate(),
        List.of(tx));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final class Recording implements BlockSink {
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
