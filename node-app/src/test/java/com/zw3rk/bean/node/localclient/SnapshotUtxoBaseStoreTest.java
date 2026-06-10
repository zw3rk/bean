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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.*;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link SnapshotUtxo#byTxIn} served from an attached off-heap {@link RawUtxoStore} base (Stage
 * 4a): base inputs resolve through an O(log n) index lookup rather than a table scan, and the
 * returned {@code { [txid,ix] => txOut }} map carries the store's verbatim bytes. With a base
 * attached the table is never scanned, so this exercises the index path on a store built directly
 * (no snapshot).
 */
class SnapshotUtxoBaseStoreTest {

  @Test
  void byTxInResolvesBaseInputsThroughTheOffHeapIndex(@TempDir Path tmp) throws Exception {
    byte[] txOut1 = adaTxOut(1_234_567);
    try (RawUtxoStore store =
        RawUtxoStore.build(
            tmp.resolve("utxo"), List.of(new RawUtxoStore.Entry(txId(1), 0, txOut1)).iterator())) {
      // No overlay/persistence; with a base attached the `tables` path is never scanned.
      SnapshotUtxo utxo = new SnapshotUtxo(tmp.resolve("no-tables"), 0);
      utxo.attachBaseStore(store);

      // Query a present base input and an absent one — only the present one comes back.
      byte[] result = utxo.byTxIn(txInSet(txId(1), 0, txId(9), 0));

      CborReader r = new CborReader(MemorySegment.ofArray(result));
      assertEquals(1, r.readMapHeader(), "only the present input is returned");
      r.readArrayHeader(); // key [txid, ix]
      assertArrayEquals(txId(1), r.readByteString().toArray(ValueLayout.JAVA_BYTE));
      assertEquals(0, r.readUInt());
      assertArrayEquals(
          txOut1, r.readRawItem().toArray(ValueLayout.JAVA_BYTE), "verbatim TxOut bytes");
    }
  }

  @Test
  void byTxInEmptyWhenNoneMatch(@TempDir Path tmp) throws Exception {
    try (RawUtxoStore store =
        RawUtxoStore.build(
            tmp.resolve("utxo"),
            List.of(new RawUtxoStore.Entry(txId(1), 0, adaTxOut(10))).iterator())) {
      SnapshotUtxo utxo = new SnapshotUtxo(tmp.resolve("no-tables"), 0);
      utxo.attachBaseStore(store);
      byte[] result = utxo.byTxIn(txInSet(txId(7), 0, txId(8), 1));
      assertEquals(0, new CborReader(MemorySegment.ofArray(result)).readMapHeader());
    }
  }

  // ---- helpers ----

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[31] = (byte) seed;
    return id;
  }

  /** A Conway ada-only TxOut {@code {0: 57-byte base address, 1: coin}}. */
  private static byte[] adaTxOut(long coin) {
    byte[] addr = new byte[57]; // testnet base address, zero credentials — bytes are opaque here
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** A {@code Set TxIn} of two {@code [txid, ix]} pairs. */
  private static byte[] txInSet(byte[] a, long ai, byte[] b, long bi) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(2)
        .writeBytes(a)
        .writeUInt(ai)
        .writeArrayHeader(2)
        .writeBytes(b)
        .writeUInt(bi)
        .toByteArray();
  }
}
