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

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The per-component memory diagnostic ({@link IndexMemoryReport}) reports exact counts (ADR-0021).
 */
final class IndexMemoryReportTest {

  // One tx, three outputs: two to addr A, one (with an asset) to addr B.
  private static IngestBlock block() {
    byte[] addrA = addr((byte) 0x0a);
    byte[] addrB = addr((byte) 0x0b);
    AssetId asset = new AssetId(new byte[28], "TOKEN".getBytes());
    Transaction.Output o0 =
        new Transaction.Output(addrA, new Transaction.Value(1_000L, MultiAsset.EMPTY));
    Transaction.Output o1 =
        new Transaction.Output(addrA, new Transaction.Value(2_000L, MultiAsset.EMPTY));
    Transaction.Output o2 =
        new Transaction.Output(
            addrB, new Transaction.Value(3_000L, new MultiAsset(Map.of(asset, BigInteger.TEN))));
    Transaction tx = new Transaction(filled((byte) 0x77), List.of(), List.of(o0, o1, o2), 0L);
    return new IngestBlock(new IndexPoint(42, filled((byte) 0x01)), 1, List.of(btx(tx)));
  }

  @Test
  void onHeapReportCountsEachComponent() {
    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(block());
    IndexMemoryReport r = idx.memoryReport();

    assertEquals(3, r.matchCount(), "3 outputs");
    assertEquals(1, sec(r, "byCreatingTx").keys(), "one creating tx");
    assertEquals(3, sec(r, "byCreatingTx").refs(), "3 outputs created by it");
    assertEquals(2, sec(r, "byAddress").keys(), "two distinct addresses");
    assertEquals(3, sec(r, "byAddress").refs());
    assertEquals(1, sec(r, "byAsset").keys(), "one asset");
    assertEquals(1, sec(r, "byAsset").refs(), "in one output");
    assertTrue(r.totalBytes() > 0);
  }

  @Test
  void offHeapReportHasExactMmapBytes(@TempDir Path dir) throws IOException {
    try (OffHeapIndex off = new OffHeapIndex(dir, 1024)) {
      off.apply(block());
      IndexMemoryReport r = off.memoryReport();
      assertTrue(r.exactBytes(), "off-heap bytes are exact mmap usage");
      assertEquals(3, r.matchCount());
      assertEquals(2, sec(r, "byAddress").keys());
      assertTrue(r.matchBytes() > 0, "matches map used mmap bytes");
      assertTrue(sec(r, "byAddress").bytes() > 0, "byAddress used mmap bytes");
    }
  }

  private static IndexMemoryReport.Secondary sec(IndexMemoryReport r, String name) {
    return r.secondaries().stream().filter(s -> s.name().equals(name)).findFirst().orElseThrow();
  }

  private static BlockTransaction btx(Transaction tx) {
    WitnessSet empty = ConwayTx.decodeWitnessSet(new byte[] {(byte) 0xA0});
    return new BlockTransaction(tx, new byte[0], empty, new byte[] {(byte) 0xA0}, null, true);
  }

  private static byte[] addr(byte b) {
    byte[] a = new byte[29]; // Shelley payment-key-hash address (0x61 header + 28-byte hash)
    a[0] = 0x61;
    for (int i = 1; i < 29; i++) {
      a[i] = b;
    }
    return a;
  }

  private static byte[] filled(byte b) {
    byte[] x = new byte[32];
    java.util.Arrays.fill(x, b);
    return x;
  }
}
