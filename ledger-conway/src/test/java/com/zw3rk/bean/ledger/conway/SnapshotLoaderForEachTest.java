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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link SnapshotLoader#forEachUtxo} streams each snapshot UTxO with its raw CIP-19 address (rules
 * 4/8). The tables file is built from the same real Preview MemPack TxOut vectors {@link
 * MemPackTxOutTest} uses, and the stream is cross-checked against the proven {@link
 * SnapshotLoader#loadUtxo} — same keys and coins — while additionally surfacing the address that
 * {@code loadUtxo}'s {@link UtxoEntry} discards.
 */
final class SnapshotLoaderForEachTest {

  @TempDir Path dir;
  private static final HexFormat HEX = HexFormat.of();

  /** A tag-0 enterprise ada-only output (full CompactAddr). */
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");

  /** A tag-4 inline-datum output. */
  private static final byte[] TAG4_INLINE =
      HEX.parseHex(
          "041d70bbaf8ca900440d2bf53afe3697d041392cb3cac4bc509ada17b8f8da01d8b1600148"
              + "01000000000000000c002800e3865ada8b457dcf10524e600158d6a1a15a8f3d51c117f4fbbf"
              + "6b816cfb0d04d2c8cd2e094e06e1416d9516de43f2f297d7c2070a190774667720662258"
              + "20cc54e3d1fa5cccde13ea321d7170d8f1a4c7946d2ee8389a542d1d673e714280");

  /** A tag-5 output: datum hash + a PlutusV1 reference script. */
  private static final byte[] TAG5_DH_V1 =
      HEX.parseHex(
          "051d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01"
              + "01"
              + "1111111111111111111111111111111111111111111111111111111111111111"
              + "010004deadbeef");

  /**
   * A 34-byte MemPack TxIn key ({@code BigEndianTxIn}): 32-byte tx id (all {@code idByte}) ‖ the
   * 2-byte big-endian index.
   */
  private static byte[] txInKey(int idByte, int index) {
    byte[] k = new byte[34];
    Arrays.fill(k, 0, 32, (byte) idByte);
    k[32] = (byte) (index >>> 8);
    k[33] = (byte) index;
    return k;
  }

  /** Write a UTxO-HD {@code tvar} file: {@code array(1)} wrapping {@code {TxIn => TxOut}}. */
  private Path writeTables(Map<byte[], byte[]> entries) throws IOException {
    CborWriter w = new CborWriter().writeArrayHeader(1).writeMapHeader(entries.size());
    entries.forEach((k, v) -> w.writeBytes(k).writeBytes(v));
    Path f = dir.resolve("tvar");
    Files.write(f, w.toByteArray());
    return f;
  }

  @Test
  void streamsEachEntryWithRawAddressAgreeingWithLoadUtxo() throws IOException {
    Map<byte[], byte[]> entries = new LinkedHashMap<>();
    entries.put(txInKey(0xAA, 0), TAG0);
    entries.put(txInKey(0xBB, 1), TAG4_INLINE);
    entries.put(txInKey(0xCC, 2), TAG5_DH_V1);
    Path f = writeTables(entries);

    Map<Transaction.Input, UtxoEntry> oracle = SnapshotLoader.loadUtxo(f, 0);

    Map<Transaction.Input, byte[]> addrs = new HashMap<>();
    Map<Transaction.Input, UtxoEntry> streamed = new HashMap<>();
    long n =
        SnapshotLoader.forEachUtxo(
            f,
            0,
            (in, addr, e) -> {
              addrs.put(in, addr);
              streamed.put(in, e);
            });

    assertEquals(3, n, "every entry visited exactly once");
    assertEquals(oracle.keySet(), streamed.keySet(), "same inputs as loadUtxo");
    for (Transaction.Input in : oracle.keySet()) {
      assertEquals(oracle.get(in).coin(), streamed.get(in).coin(), "coin matches loadUtxo");
      assertTrue(addrs.get(in).length > 0, "raw address surfaced");
    }

    // The raw address equals MemPackTxOut.addressOf on the vector (the part loadUtxo drops).
    Transaction.Input tag0In = new Transaction.Input(filled(0xAA), 0);
    assertArrayEquals(MemPackTxOut.addressOf(MemorySegment.ofArray(TAG0), 0), addrs.get(tag0In));
    assertEquals(0x60, addrs.get(tag0In)[0] & 0xFF, "enterprise testnet address header");

    // The tag-5 entry carries its reference script through the stream (TX-10 parity with loadUtxo).
    Transaction.Input tag5In = new Transaction.Input(filled(0xCC), 2);
    assertNotNull(streamed.get(tag5In).referenceScriptHash(), "reference script preserved");
  }

  @Test
  void emptyMapVisitsNothing() throws IOException {
    Path f = writeTables(new LinkedHashMap<>());
    long n = SnapshotLoader.forEachUtxo(f, 0, (in, addr, e) -> {});
    assertEquals(0, n);
  }

  private static byte[] filled(int b) {
    byte[] x = new byte[32];
    Arrays.fill(x, (byte) b);
    return x;
  }
}
