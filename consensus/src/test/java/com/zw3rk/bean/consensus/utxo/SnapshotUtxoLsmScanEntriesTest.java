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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * DEBUG-EPOCHSTATE (tag 8): {@link SnapshotUtxoLsm#scanLiveEntries} streams exactly the live
 * entries {@link SnapshotUtxoLsm#wholeCbor} encodes — same set, same raw values, in the same
 * TXIN order (unsigned txId, then numeric ix) — with overlay creates interleaved at their sorted
 * position and spends excluded. The splice packs each streamed entry, so any divergence here is a
 * byte-exact oracle failure downstream.
 */
final class SnapshotUtxoLsmScanEntriesTest {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final HexFormat HEX = HexFormat.of();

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

  private record Entry(byte[] txId, long ix, byte[] value) {}

  private static List<Entry> scan(SnapshotUtxoLsm utxo) {
    List<Entry> out = new ArrayList<>();
    utxo.scanLiveEntries(
        (txId, ix, value) -> out.add(new Entry(txId.clone(), ix, value.clone())));
    return out;
  }

  private static List<Transaction.Input> wholeCborKeys(byte[] cbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    List<Transaction.Input> keys = new ArrayList<>();
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      r.readArrayHeader();
      byte[] txid = r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
      long ix = r.readUInt();
      r.skipValue(); // the cli-form value
      keys.add(new Transaction.Input(txid, ix));
    }
    return keys;
  }

  @Test
  void scanMatchesWholeCborInTxInOrder(@TempDir Path dir) throws Exception {
    byte[] out1 = conwayTxOut(enterpriseAddr(1), 1_000_001L);
    byte[] out1b = conwayTxOut(enterpriseAddr(2), 1_000_002L);
    byte[] out9 = conwayTxOut(enterpriseAddr(9), 1_000_009L);
    byte[] out5 = conwayTxOut(enterpriseAddr(5), 2_000_005L);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(txId(1), 0, out1),
                        new RawUtxoStore.Entry(txId(1), 1, out1b),
                        new RawUtxoStore.Entry(txId(9), 0, out9))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
      overlay.put(txId(5), 0, out5, 51); // settled create, sorts between id1 and id9
      overlay.delete(txId(9), 0, 51); // settled spend of a snapshot/base output

      List<Entry> got = scan(utxo);
      assertEquals(3, got.size(), "the spend is excluded, the create interleaved");
      assertArrayEquals(txId(1), got.get(0).txId());
      assertEquals(0L, got.get(0).ix());
      assertArrayEquals(out1, got.get(0).value(), "verbatim stored Conway TxOut");
      assertArrayEquals(txId(1), got.get(1).txId());
      assertEquals(1L, got.get(1).ix(), "same txId orders by numeric ix");
      assertArrayEquals(out1b, got.get(1).value());
      assertArrayEquals(txId(5), got.get(2).txId());
      assertEquals(0L, got.get(2).ix());
      assertArrayEquals(out5, got.get(2).value());

      // The same key sequence wholeCbor encodes (cli form).
      List<Transaction.Input> keys = wholeCborKeys(utxo.wholeCbor());
      assertEquals(3, keys.size());
      for (int i = 0; i < 3; i++) {
        assertTrue(
            Arrays.equals(got.get(i).txId(), keys.get(i).txId())
                && got.get(i).ix() == keys.get(i).index(),
            "entry "
                + i
                + " scan="
                + HEX.formatHex(got.get(i).txId())
                + "/"
                + got.get(i).ix()
                + " whole="
                + HEX.formatHex(keys.get(i).txId())
                + "/"
                + keys.get(i).index());
      }
      Map<String, Integer> seen = new LinkedHashMap<>();
      for (Entry e : got) {
        String k = HEX.formatHex(e.txId()) + "/" + e.ix();
        assertTrue(seen.put(k, 1) == null, "each live key scanned exactly once: " + k);
      }
    }
  }

  @Test
  void anUnbuiltStoreScansNothing(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, null, overlay, new LedgerPoint(50, new byte[32]), 2160, null);
      List<Entry> got = scan(utxo);
      assertTrue(got.isEmpty(), "no base, no entries");
    }
  }
}
