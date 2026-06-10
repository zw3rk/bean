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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests the Stage-3 bootstrap: scanning a UTxO-HD {@code tables} map ({@code array(1)} wrapping
 * {@code byteString(MemPack TxIn) => byteString(MemPack TxOut)}) into a {@link RawUtxoStore}. The
 * MemPack TxOut → Conway re-encoding is exercised separately (gated) by {@code
 * MithrilSnapshotLoadTest}; here we drive the scan/build glue with an identity value transform so
 * arbitrary value bytes (incl. embedded zeros) round-trip, and pin the MemPack TxIn key parsing
 * (32-byte txId ‖ big-endian ix).
 */
class RawUtxoBootstrapTest {

  @Test
  void bootstrapsTablesMap(@TempDir Path tmp) throws Exception {
    Path tablesFile = tmp.resolve("tables");
    Path storeDir = tmp.resolve("utxo");

    // array(1) wrapping a 3-entry map of MemPack TxIn => MemPack TxOut byte strings.
    CborWriter w = new CborWriter().writeArrayHeader(1).writeMapHeader(3);
    w.writeBytes(memPackTxIn(0x0A, 0)).writeBytes(new byte[] {1, 2, 3});
    w.writeBytes(memPackTxIn(0x0B, 5)).writeBytes(new byte[] {0, 0, 9}); // embedded zeros
    w.writeBytes(memPackTxIn(0x0C, 258)).writeBytes(new byte[] {(byte) 0xFF}); // 2-byte ix
    Files.write(tablesFile, w.toByteArray());

    // Identity transform: store the MemPack TxOut bytes verbatim so we can assert exact round-trip.
    try (RawUtxoStore store =
        RawUtxoBootstrap.fromTables(tablesFile, storeDir, v -> v.toArray(ValueLayout.JAVA_BYTE))) {
      assertEquals(3, store.size());
      assertArrayEquals(new byte[] {1, 2, 3}, store.get(txId(0x0A), 0).orElseThrow());
      assertArrayEquals(new byte[] {0, 0, 9}, store.get(txId(0x0B), 5).orElseThrow());
      assertArrayEquals(new byte[] {(byte) 0xFF}, store.get(txId(0x0C), 258).orElseThrow());
      assertTrue(store.get(txId(0x0B), 0).isEmpty(), "ix is part of the key");
      assertTrue(store.get(txId(0xFF), 0).isEmpty(), "absent key");
    }

    // The store persists: a fresh open() over the same dir reads the same entries (no re-scan).
    try (RawUtxoStore reopened = RawUtxoStore.open(storeDir)) {
      assertEquals(3, reopened.size());
      assertArrayEquals(new byte[] {(byte) 0xFF}, reopened.get(txId(0x0C), 258).orElseThrow());
    }
  }

  @Test
  void emptyTablesMap(@TempDir Path tmp) throws Exception {
    Path tablesFile = tmp.resolve("tables");
    Files.write(tablesFile, new CborWriter().writeArrayHeader(1).writeMapHeader(0).toByteArray());
    try (RawUtxoStore store =
        RawUtxoBootstrap.fromTables(
            tablesFile, tmp.resolve("utxo"), v -> v.toArray(ValueLayout.JAVA_BYTE))) {
      assertEquals(0, store.size());
      assertTrue(store.get(txId(1), 0).isEmpty());
    }
  }

  // ---- MemPack TxIn synthesis (mirror of the bootstrap's parsing) ----

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[31] = (byte) seed;
    return id;
  }

  /** A MemPack TxIn key: the 32-byte txId followed by the minimal big-endian TxIx bytes. */
  private static byte[] memPackTxIn(int seed, long ix) {
    int nbytes = 0;
    for (long t = ix; t != 0; t >>>= 8) {
      nbytes++;
    }
    byte[] key = new byte[32 + nbytes];
    System.arraycopy(txId(seed), 0, key, 0, 32);
    for (int b = 0; b < nbytes; b++) {
      key[key.length - 1 - b] = (byte) (ix >>> (8 * b));
    }
    return key;
  }
}
