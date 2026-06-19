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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Match.DatumRef;
import com.zw3rk.bean.index.Match.Spend;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Off-heap match store: MatchCodec round-trip + IndexSegment-backed reads vs in-memory (rules 4/8). */
final class SegmentMatchStoreTest {

  @TempDir Path dir;

  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);

  @Test
  void matchCodecRoundTripsEveryField() {
    Match spent =
        Match.created(
                new OutputRef(Fixtures.txId(0x11), 0),
                2,
                addrA,
                1_000_000L,
                Fixtures.oneAsset(Fixtures.asset(0x0A, "BEAN"), 5),
                DatumRef.ofInline(Fixtures.hash32(0x01), new byte[] {(byte) 0x80}),
                Fixtures.hash28(0x44),
                Fixtures.point(100, 0xA1))
            .withSpend(new Spend(Fixtures.point(200, 0xB2), Fixtures.txId(0x22), 1, new byte[] {(byte) 0x9f, (byte) 0xff}));

    assertEquals(spent, MatchCodec.decode(MatchCodec.encode(spent)), "lossless round-trip");
  }

  @Test
  void segmentBackedReadsMatchInMemory() throws IOException {
    InMemoryIndex index = new InMemoryIndex();
    Transaction tx =
        Fixtures.tx(
            0x10,
            List.of(),
            List.of(
                Fixtures.adaOut(addrA, 1_000_000L), // (0x10,0) — will be spent
                Fixtures.assetOut(addrB, 2_000_000L, Fixtures.oneAsset(Fixtures.asset(0x0A, "BEAN"), 7)), // assets
                Fixtures.datumOut(addrA, 3_000_000L, new Transaction.Output.OutputDatum(null, new byte[] {(byte) 0xd8, 0x79, (byte) 0x80})), // inline datum
                new Transaction.Output(addrB, Transaction.Value.ada(4_000_000L), 0, 0, null, Fixtures.hash28(0x44), null, 0))); // ref-script hash
    index.apply(new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of(Fixtures.btx(tx))));
    index.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(Fixtures.btx(Fixtures.tx(0x20, List.of(Fixtures.input(0x10, 0)), List.of(Fixtures.adaOut(addrA, 900_000L)))))));

    try (SegmentMatchStore store = SegmentMatchStore.build(dir.resolve("matches"), index.allMatches())) {
      assertEquals(index.matchCount(), store.size());
      for (Match m : index.allMatches()) {
        assertEquals(m, store.get(m.ref()).orElseThrow(), m.ref().toString());
      }
      assertTrue(store.get(new OutputRef(Fixtures.txId(0x99), 0)).isEmpty());
    }

    // Reopen from disk and re-check one entry.
    try (SegmentMatchStore reopened = SegmentMatchStore.open(dir.resolve("matches"))) {
      OutputRef ref = new OutputRef(Fixtures.txId(0x10), 1);
      assertEquals(index.getMatch(ref).orElseThrow(), reopened.get(ref).orElseThrow());
    }
  }
}
