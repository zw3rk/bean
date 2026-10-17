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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression test for {@code Z-UTXOWHOLE}:
 *
 * <ol>
 *   <li>{@link SnapshotUtxoLsm#wholeCbor()} enforces a hard byte ceiling on the serialized {@code
 *       GetUTxOWhole} CBOR response and throws {@link IllegalStateException} as soon as the emitted
 *       UTxO exceeds {@code maxBytes}.
 *   <li>{@link SnapshotUtxoLsm#byTxIn(byte[])} validates that every queried {@code TxIn} has a
 *       32-byte transaction id and non-negative output index, rejecting malformed queries with
 *       {@link CborException} instead of {@link ArrayIndexOutOfBoundsException}.
 * </ol>
 */
final class Regression_z_utxowhole_bounded_whole_utxo {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[31] = (byte) seed;
    return id;
  }

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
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

  private static byte[] txInQuery(byte[] txid, long ix) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txid)
        .writeUInt(ix)
        .toByteArray();
  }

  @Test
  void wholeCbor_exceedsMaxBytes_throwsIllegalStateExceptionImmediately(@TempDir Path dir)
      throws Exception {
    List<RawUtxoStore.Entry> entries = new ArrayList<>();
    for (int i = 1; i <= 10; i++) {
      entries.add(
          new RawUtxoStore.Entry(txId(i), 0, conwayTxOut(enterpriseAddr(i), 1_000_000L + i)));
    }
    try (RawUtxoStore base = RawUtxoStore.build(dir.resolve("base"), entries.iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, null);

      System.setProperty("cardano.bean.n2c.maxWholeUtxoBytes", "128");
      try {
        IllegalStateException ex = assertThrows(IllegalStateException.class, utxo::wholeCbor);
        assertTrue(ex.getMessage().contains("128"), ex.getMessage());
      } finally {
        System.clearProperty("cardano.bean.n2c.maxWholeUtxoBytes");
      }

      Method boundedWholeCbor = SnapshotUtxoLsm.class.getDeclaredMethod("wholeCbor", int.class);
      boundedWholeCbor.setAccessible(true);
      InvocationTargetException ite =
          assertThrows(InvocationTargetException.class, () -> boundedWholeCbor.invoke(utxo, 256));
      assertTrue(ite.getTargetException() instanceof IllegalStateException);
      assertTrue(ite.getTargetException().getMessage().contains("256"));

      byte[] withinLimit = (byte[]) boundedWholeCbor.invoke(utxo, 4096);
      assertNotNull(withinLimit);
      assertTrue(withinLimit.length > 256 && withinLimit.length <= 4096);

      // Settled overlay entries exceeding maxBytes must also fail fast after scanLive without
      // triggering LsmUtxoStore's 17-attempt retry loop.
      overlay.put(txId(99), 0, conwayTxOut(enterpriseAddr(1), 5_000_000L), 51);
      assertThrows(IllegalStateException.class, () -> utxo.wholeCbor(64));

      // GetUTxOByAddress enforces the same byte ceiling.
      byte[] addrQuery =
          new CborWriter()
              .writeTag(258)
              .writeArrayHeader(1)
              .writeBytes(enterpriseAddr(1))
              .toByteArray();
      assertThrows(IllegalStateException.class, () -> utxo.byAddress(addrQuery, 64));
    }
  }

  @Test
  void byTxIn_malformedTxIdLength_throwsCborException(@TempDir Path dir) throws Exception {
    List<RawUtxoStore.Entry> entries =
        List.of(new RawUtxoStore.Entry(txId(1), 0, conwayTxOut(enterpriseAddr(1), 2_000_000L)));
    try (RawUtxoStore base = RawUtxoStore.build(dir.resolve("base"), entries.iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, 0, base, overlay, new LedgerPoint(50, new byte[32]), 2160, null);

      // 0-byte txid
      assertThrows(CborException.class, () -> utxo.byTxIn(txInQuery(new byte[0], 0)));
      // 31-byte txid
      assertThrows(CborException.class, () -> utxo.byTxIn(txInQuery(new byte[31], 0)));
      // 33-byte txid
      assertThrows(CborException.class, () -> utxo.byTxIn(txInQuery(new byte[33], 0)));
    }
  }
}
