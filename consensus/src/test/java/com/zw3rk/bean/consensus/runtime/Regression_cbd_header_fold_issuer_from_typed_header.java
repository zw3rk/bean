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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression (CBOR dataset triage, cluster header-decoder-skips-fields, review round): the ledger
 * fold takes the block producer from the header the block already carries, read by the typed
 * reader, not from a second partial reader. A Leios ranking block whose header is written in the
 * outer form {@code 9f ff body sig} (the consensus {@code RecD} decoder takes it, {@code Coders.hs}
 * at {@code d93c6546}) is admitted by ChainSync and BlockFetch, so the fold must fold it too and
 * credit the producer.
 */
final class Regression_cbd_header_fold_issuer_from_typed_header {

  private static byte[] filled(int n, int v) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) v);
    return a;
  }

  private static byte[] headerBody(byte[] issuerVkey) {
    return new CborWriter()
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(100)
        .writeNull()
        .writeBytes(issuerVkey)
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(0)
        .writeBytes(filled(32, 0x00))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(12)
        .writeUInt(0)
        .toByteArray();
  }

  /** A Dijkstra ranking block; {@code breakFirst} writes the header as {@code 9f ff body sig}. */
  private static byte[] block(byte[] issuerVkey, boolean breakFirst) {
    CborWriter header = new CborWriter();
    if (breakFirst) {
      header.writeEncoded(new byte[] {(byte) 0x9f, (byte) 0xff});
    } else {
      header.writeArrayHeader(2);
    }
    header.writeEncoded(headerBody(issuerVkey)).writeBytes(filled(448, 0x77));
    byte[] emptyArray = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8)
        .writeArrayHeader(7)
        .writeEncoded(header.toByteArray())
        .writeEncoded(emptyArray)
        .writeEncoded(emptyArray)
        .writeEncoded(emptyMap)
        .writeEncoded(emptyArray)
        .writeNull()
        .writeNull()
        .toByteArray();
  }

  private static void foldAndCredit(boolean breakFirst) {
    byte[] issuer = filled(32, 0xC0);
    LedgerStateTracker t = new LedgerStateTracker();
    t.applyBlock(new LedgerPoint(100L, filled(32, 0xD0)), block(issuer, breakFirst));
    String pool = HexFormat.of().formatHex(Blake2b.hash224(issuer));
    assertEquals(1L, t.ledgerState().blocksThisEpochOf(pool), "the producer is credited once");
  }

  @Test
  void aBlockWithTheDefiniteOuterHeaderCreditsItsProducer() {
    foldAndCredit(false);
  }

  @Test
  void aBlockWithTheBreakFirstOuterHeaderCreditsItsProducer() {
    foldAndCredit(true);
  }
}
