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
package com.zw3rk.bean.consensus.utxo;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.StockTxOut;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS82(a) — {@code GetUTxOWhole} ({@link SnapshotUtxoLsm#wholeCbor}): the complete live UTxO, in
 * the stock node's container form, streamed from the off-heap base plus the small overlay/volatile
 * layers in one pass (bounded memory — see the method's javadoc). This mirrors {@link
 * SnapshotUtxoLsmUtxoMapCborTest}'s container-form/ordering checks for the (query-bounded) {@code
 * byTxIn}/{@code byAddress} replies, plus the overlay-settled and volatile-window merge that only
 * the unfiltered whole-UTxO scan exercises.
 */
final class SnapshotUtxoLsmWholeUtxoTest {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final HexFormat HEX = HexFormat.of();
  private static final int LENGTH_THRESHOLD = 23;

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[31] = (byte) seed;
    return id;
  }

  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60; // enterprise, testnet
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static Map<Transaction.Input, String> decodeUtxoMap(byte[] cbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    Map<Transaction.Input, String> m = new LinkedHashMap<>();
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      r.readArrayHeader();
      byte[] txid = r.readByteString().toArray(JAVA_BYTE);
      long ix = r.readUInt();
      m.put(new Transaction.Input(txid, ix), HEX.formatHex(r.readRawItem().toArray(JAVA_BYTE)));
    }
    assertFalse(r.hasRemaining(), "the reply decodes exactly — no trailing bytes, no stray break");
    return m;
  }

  private static List<Transaction.Input> ordTxInOrder(Iterable<Transaction.Input> ins) {
    List<Transaction.Input> list = new ArrayList<>();
    ins.forEach(list::add);
    list.sort(
        Comparator.<Transaction.Input, byte[]>comparing(
                Transaction.Input::txId, Arrays::compareUnsigned)
            .thenComparingLong(Transaction.Input::index));
    return list;
  }

  @Test
  void aNodeWithNoBaseServesNull(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, null, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
      assertNull(utxo.wholeCbor(), "no base store: GetUTxOWhole has no source to enumerate");
    }
  }

  @Test
  void anEmptyBaseIsTheOneByteEmptyMap(@TempDir Path dir) throws Exception {
    try (RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("base"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
      assertArrayEquals(new byte[] {(byte) 0xa0}, utxo.wholeCbor());
    }
  }

  @Test
  void exactly23EntriesKeepTheDefiniteMap(@TempDir Path dir) throws Exception {
    Map<Transaction.Input, String> expected = new LinkedHashMap<>();
    List<RawUtxoStore.Entry> entries = new ArrayList<>();
    for (int i = 1; i <= LENGTH_THRESHOLD; i++) {
      byte[] id = txId(i);
      byte[] out = conwayTxOut(enterpriseAddr(i % 40), 1_000_000L + i);
      entries.add(new RawUtxoStore.Entry(id, 0, out));
      expected.put(new Transaction.Input(id, 0), HEX.formatHex(StockTxOut.encode(out)));
    }
    try (RawUtxoStore base = RawUtxoStore.build(dir.resolve("base"), entries.iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
      byte[] reply = utxo.wholeCbor();
      assertEquals(
          0xa0 | LENGTH_THRESHOLD,
          reply[0] & 0xff,
          "23 entries stay definite: the one-byte map(23) header 0xb7");
      assertEquals(expected, decodeUtxoMap(reply));
    }
  }

  @Test
  void moreThan23EntriesEmitAnIndefiniteMapInOrdTxInOrder(@TempDir Path dir) throws Exception {
    Map<Transaction.Input, String> expected = new LinkedHashMap<>();
    List<RawUtxoStore.Entry> entries = new ArrayList<>();
    // 30, inserted out of txId order, so Ord TxIn order and insertion order genuinely disagree.
    int[] seeds = {
      15, 3, 27, 1, 30, 2, 29, 4, 28, 5, 26, 6, 25, 7, 24, 8, 23, 9, 22, 10, 21, 11, 20, 12, 19, 13,
      18, 14, 17, 16
    };
    for (int seed : seeds) {
      byte[] id = txId(seed);
      byte[] out = conwayTxOut(enterpriseAddr(seed % 40), 1_000_000L + seed);
      entries.add(new RawUtxoStore.Entry(id, 0, out));
      expected.put(new Transaction.Input(id, 0), HEX.formatHex(StockTxOut.encode(out)));
    }
    try (RawUtxoStore base = RawUtxoStore.build(dir.resolve("base"), entries.iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
      byte[] reply = utxo.wholeCbor();
      assertEquals(
          0xbf, reply[0] & 0xff, "a 30-entry map must open with the indefinite header 0xbf");
      assertEquals(0xff, reply[reply.length - 1] & 0xff, "closed by a break byte");
      Map<Transaction.Input, String> decoded = decodeUtxoMap(reply);
      assertEquals(expected, decoded);
      List<Transaction.Input> emitted = new ArrayList<>(decoded.keySet());
      assertEquals(
          ordTxInOrder(emitted).stream()
              .map(i -> HEX.formatHex(i.txId()) + "#" + i.index())
              .toList(),
          emitted.stream().map(i -> HEX.formatHex(i.txId()) + "#" + i.index()).toList(),
          "GetUTxOWhole must be emitted in Ord TxIn order (txId bytes, then index), not base scan"
              + " order");
    }
  }

  @Test
  void aSettledOverlayCreateIsIncludedAtItsSortedPosition(@TempDir Path dir) throws Exception {
    byte[] baseId1 = txId(1);
    byte[] baseId9 = txId(9);
    byte[] baseOut1 = conwayTxOut(enterpriseAddr(1), 1_000_001L);
    byte[] baseOut9 = conwayTxOut(enterpriseAddr(9), 1_000_009L);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(baseId1, 0, baseOut1),
                        new RawUtxoStore.Entry(baseId9, 0, baseOut9))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
      // A post-snapshot create, settled directly into the overlay (key sorts between id1 and id9).
      byte[] createdId = txId(5);
      byte[] createdOut = conwayTxOut(enterpriseAddr(5), 2_000_005L);
      overlay.put(createdId, 0, createdOut, 51);

      Map<Transaction.Input, String> expected = new LinkedHashMap<>();
      expected.put(new Transaction.Input(baseId1, 0), HEX.formatHex(StockTxOut.encode(baseOut1)));
      expected.put(
          new Transaction.Input(createdId, 0), HEX.formatHex(StockTxOut.encode(createdOut)));
      expected.put(new Transaction.Input(baseId9, 0), HEX.formatHex(StockTxOut.encode(baseOut9)));
      assertEquals(expected, decodeUtxoMap(utxo.wholeCbor()));
    }
  }

  @Test
  void aSettledOverlayTombstoneExcludesTheBaseEntry(@TempDir Path dir) throws Exception {
    byte[] baseId1 = txId(1);
    byte[] baseId9 = txId(9);
    byte[] baseOut1 = conwayTxOut(enterpriseAddr(1), 1_000_001L);
    byte[] baseOut9 = conwayTxOut(enterpriseAddr(9), 1_000_009L);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(baseId1, 0, baseOut1),
                        new RawUtxoStore.Entry(baseId9, 0, baseOut9))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
      overlay.delete(baseId1, 0, 51); // settled spend of a snapshot/base output

      Map<Transaction.Input, String> expected = new LinkedHashMap<>();
      expected.put(new Transaction.Input(baseId9, 0), HEX.formatHex(StockTxOut.encode(baseOut9)));
      assertEquals(expected, decodeUtxoMap(utxo.wholeCbor()));
    }
  }

  /**
   * One tx spending {@code spends} and creating {@code outs} — applied as a VOLATILE block. The
   * created outputs are keyed by the canonical txid over the body bytes ({@code
   * ConwayTx.txId(rawBody)}, per {@link UtxoBlockDiff}), not by any id the synthetic {@link
   * Transaction} record below carries — returned alongside so the test can predict the created
   * outputs' keys.
   */
  private record SyntheticBlock(ConwayBlockBody body, byte[] createdTxId) {}

  private static SyntheticBlock block(List<Transaction.Input> spends, List<byte[]> outs) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(spends.size());
    for (Transaction.Input s : spends) {
      w.writeArrayHeader(2).writeBytes(s.txId()).writeUInt(s.index());
    }
    w.writeUInt(1).writeArrayHeader(outs.size());
    for (byte[] o : outs) {
      w.writeEncoded(o);
    }
    byte[] body = w.toByteArray();
    Transaction tx = new Transaction(new byte[0], List.copyOf(spends), List.of(), 0);
    return new SyntheticBlock(
        new ConwayBlockBody(
            List.of(new ConwayBlockBody.BlockTransaction(tx, body, null, null, null, true))),
        com.zw3rk.bean.ledger.conway.ConwayTx.txId(body));
  }

  @Test
  void aVolatileCreateAndSpendAreReflectedBeforeAnythingSettles(@TempDir Path dir)
      throws Exception {
    byte[] baseId1 = txId(1);
    byte[] baseId9 = txId(9);
    byte[] baseOut1 = conwayTxOut(enterpriseAddr(1), 1_000_001L);
    byte[] baseOut9 = conwayTxOut(enterpriseAddr(9), 1_000_009L);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(baseId1, 0, baseOut1),
                        new RawUtxoStore.Entry(baseId9, 0, baseOut9))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, 500_000, null);

      // Baseline: both base outputs present, nothing applied yet.
      assertEquals(2, decodeUtxoMap(utxo.wholeCbor()).size());

      // Apply ONE block (never flushed, so this lands in the volatile window only): spend baseId1,
      // create one new output.
      byte[] createdOut = conwayTxOut(enterpriseAddr(5), 2_000_005L);
      SyntheticBlock synthetic =
          block(List.of(new Transaction.Input(baseId1, 0)), List.of(createdOut));
      utxo.apply(new LedgerPoint(51, new byte[] {1}), synthetic.body());

      Map<Transaction.Input, String> decoded = decodeUtxoMap(utxo.wholeCbor());
      assertFalse(
          decoded.containsKey(new Transaction.Input(baseId1, 0)), "spent in the volatile window");
      assertEquals(
          HEX.formatHex(StockTxOut.encode(baseOut9)),
          decoded.get(new Transaction.Input(baseId9, 0)));
      assertEquals(
          HEX.formatHex(StockTxOut.encode(createdOut)),
          decoded.get(new Transaction.Input(synthetic.createdTxId(), 0)),
          "the new volatile output, stock-encoded");
      assertEquals(2, decoded.size(), "baseId9 unchanged + the one new volatile output");
    }
  }
}
