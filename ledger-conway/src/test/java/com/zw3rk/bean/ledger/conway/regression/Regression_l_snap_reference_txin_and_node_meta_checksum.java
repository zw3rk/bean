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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.api.LedgerSnapshotReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L-SNAP follow-ups: both snapshot readers use the reference key layout, and the facade accepts the
 * metadata checksum a real node writes.
 *
 * <p><b>TxIn key.</b> ouroboros-consensus {@code BigEndianTxIn} writes the 32-byte tx id, then the
 * {@code Word16} {@code TxIx} byte-swapped to big-endian: always 34 bytes, so index 1 is {@code
 * txid‖00‖01}. {@link SnapshotLoader} still accepted a 33-byte key. {@link LedgerSnapshotReader}
 * read the index as a variable-length big-endian number and rejected {@code txid‖00‖01} as a
 * "non-canonical leading zero", so it failed at output 0 of a real preview snapshot.
 *
 * <p><b>Metadata checksum.</b> The {@code utxohd-mem} snapshot writer ({@code V2/InMemory.hs
 * implTakeSnapshot}) records {@code crcOfConcat(crc(state), crc(tables))}, where {@code crcOfConcat
 * a b} ({@code Util/CRC.hs}) is the CRC-32 of the two CRCs rendered as ASCII decimal ({@code
 * word32Dec}) and concatenated. The loader checks the same value. The facade compared the metadata
 * with {@code crc(state)} alone, so it refused a real node 11.1.2 snapshot (preview e1431: metadata
 * 1513168799 = crc32("376451221" ++ "4019612950")).
 */
final class Regression_l_snap_reference_txin_and_node_meta_checksum {

  @TempDir Path temp;

  private static final HexFormat HEX = HexFormat.of();

  /** A real tag-0 enterprise ada-only preview TxOut. */
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");

  private static final LedgerSnapshotReader.Limits LIMITS =
      new LedgerSnapshotReader.Limits(
          1 << 20, 1 << 20, 100, 1 << 16, 1 << 16, 100, 1 << 16, 1 << 16);

  // ---- SnapshotLoader: exactly 34 bytes -------------------------------------------------------

  @Test
  void snapshotLoaderRejectsAThirtyThreeByteKey() throws IOException {
    Path tvar = temp.resolve("tvar");
    Files.write(tvar, table(key(0xAA, "07")));
    assertThrows(RuntimeException.class, () -> SnapshotLoader.loadUtxo(tvar));
    assertThrows(
        RuntimeException.class, () -> SnapshotLoader.forEachUtxo(tvar, 0, (i, a, e) -> {}));
  }

  // ---- LedgerSnapshotReader: the fixed big-endian layout --------------------------------------

  @Test
  void facadeDecodesTheReferenceKeyForIndexOne() throws IOException {
    // txid ‖ 00 ‖ 01 — what a real node writes for TxIx 1 (the first key of the preview snapshot).
    Path snapshot = snapshot("one", table(key(0x01, "0001")));
    try (LedgerSnapshotReader reader = LedgerSnapshotReader.open(snapshot, 0, LIMITS);
        LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
      assertEquals(1, cursor.next().reference().index());
      assertFalse(cursor.hasNext());
    }
  }

  @Test
  void facadeDecodesTheLargestTxIx() throws IOException {
    Path snapshot = snapshot("max", table(key(0x02, "ffff")));
    try (LedgerSnapshotReader reader = LedgerSnapshotReader.open(snapshot, 0, LIMITS);
        LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
      assertEquals(65_535, cursor.next().reference().index());
    }
  }

  @Test
  void facadeRejectsEveryKeyLengthButThirtyFour() throws IOException {
    for (String index : new String[] {"", "01", "010000", "7fffffffffffffff"}) {
      Path snapshot = snapshot("len-" + index.length(), table(key(0x03, index)));
      try (LedgerSnapshotReader reader = LedgerSnapshotReader.open(snapshot, 0, LIMITS);
          LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
        assertThrows(
            LedgerSnapshotReader.SnapshotFormatException.class,
            cursor::next,
            "a " + (32 + index.length() / 2) + "-byte key");
      }
    }
  }

  // ---- LedgerSnapshotReader: the node's metadata checksum -------------------------------------

  @Test
  void facadeAcceptsTheNodeMetadataChecksum() throws IOException {
    Path snapshot = snapshot("node-meta", table(key(0x04, "0001")));
    LedgerSnapshotReader.open(snapshot, 0, LIMITS).close();
  }

  @Test
  void facadeRejectsANodeChecksumOverDifferentTables() throws IOException {
    Path snapshot = snapshot("node-meta-bad", table(key(0x05, "0001")));
    // Change one table byte after the metadata was computed: the tables CRC no longer matches.
    Path tables = snapshot.resolve("tables/tvar");
    byte[] altered = Files.readAllBytes(tables);
    altered[altered.length - 1] ^= 1;
    Files.write(tables, altered);
    assertThrows(
        LedgerSnapshotReader.SnapshotFormatException.class,
        () -> LedgerSnapshotReader.open(snapshot, 0, LIMITS));
  }

  @Test
  void theNodeChecksumMatchesTheRealPreviewSnapshot() {
    // Pins the formula to the real e1431 metadata, independent of any fixture this test builds.
    assertEquals(1_513_168_799L, crcOfConcat(376_451_221L, 4_019_612_950L));
  }

  // ---- fixtures -------------------------------------------------------------------------------

  private static byte[] key(int fill, String indexHex) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) fill);
    byte[] index = HEX.parseHex(indexHex);
    byte[] out = Arrays.copyOf(id, 32 + index.length);
    System.arraycopy(index, 0, out, 32, index.length);
    return out;
  }

  private static byte[] table(byte[] key) {
    return new CborWriter()
        .writeArrayHeader(1)
        .writeMapHeader(1)
        .writeBytes(key)
        .writeBytes(TAG0)
        .toByteArray();
  }

  /** A snapshot directory whose metadata carries the node's {@code crcOfConcat} checksum. */
  private Path snapshot(String name, byte[] table) throws IOException {
    Path root = temp.resolve(name);
    Files.createDirectories(root.resolve("tables"));
    byte[] state = state();
    Files.write(root.resolve("state"), state);
    Files.write(root.resolve("tables/tvar"), table);
    long checksum = crcOfConcat(crc32(state), crc32(table));
    Files.writeString(
        root.resolve("meta"),
        "{\"backend\":\"utxohd-mem\",\"checksum\":" + checksum + ",\"tablesCodecVersion\":1}");
    return root;
  }

  /** ouroboros-consensus {@code crcOfConcat}: CRC-32 of the two CRCs as ASCII decimal. */
  private static long crcOfConcat(long a, long b) {
    return crc32((a + "" + b).getBytes(StandardCharsets.US_ASCII));
  }

  private static long crc32(byte[] bytes) {
    CRC32 crc = new CRC32();
    crc.update(bytes);
    return crc.getValue();
  }

  /**
   * A minimal origin-tip state with a two-element pparams item (as in LedgerSnapshotReaderTest).
   */
  private static byte[] state() {
    byte[] pparams =
        new CborWriter().writeArrayHeader(2).writeUInt(44).writeUInt(155_381).toByteArray();
    byte[] ledger =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeMapHeader(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeEncoded(pparams)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeEncoded(ledger)
        .writeArrayHeader(2)
        .writeEncoded(new CborWriter().writeArrayHeader(0).toByteArray())
        .writeUInt(0)
        .toByteArray();
  }
}
