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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.api.LedgerSnapshotReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L-SNAP follow-up — {@link LedgerSnapshotReader} must keep a Plutus-data map as the ordered list
 * of pairs upstream defines, duplicates included.
 *
 * <p>plutus-core {@code PlutusCore.Data}: {@code Map [(Data, Data)]}, decoded by {@code decodeMap}
 * as a sequence of pairs in source order, with no uniqueness check. The reader's canonical
 * re-encoder instead sorted map entries by key and refused a repeated key. On the real preview
 * snapshot (Mithril ancillary e1431, 448,289 inline datums):
 *
 * <ul>
 *   <li>5 datums repeat a map key, so the reader stopped at output 437,930 and could not read the
 *       snapshot end to end;
 *   <li>43,727 datums have map keys out of length-first order, so the reader silently REORDERED
 *       them — a different Plutus value from the one on chain.
 * </ul>
 *
 * Both fixtures below are real table entries (key and MemPack TxOut) from that snapshot. The third
 * case is the same class of over-strictness: cborg's {@code uintegerFromBytes} reads an empty
 * bignum magnitude as 0, which the reader refused.
 */
final class Regression_l_snap_inline_datum_map_order_and_duplicates {

  @TempDir Path temp;

  private static final HexFormat HEX = HexFormat.of();

  /** Real output 771,644: inline datum {@code bf 00 00 00 01 ff} = the map [(0, 0), (0, 1)]. */
  private static final String DUP_KEY =
      "3e41f32ed94e7fbbc47583307e1ffef2285828d2f8f46cd98161a31e2ab3c4010000";

  private static final String DUP_TXOUT =
      "043900bb0d2cc0d7f7b80d3c0d7a7ac441f3865ffd297613c67f06951eb7fa619e09c3ce68a7e2bd51443bf36f"
          + "83ba547199f8d6851a92a5b7ee1f00fa890006bf00000001ff";

  /**
   * Real output 1,918,081: inline datum {@code {"constructor": 0, "fields": []}} — the longer key
   * first, so a length-first sort swaps the entries.
   */
  private static final String ORDER_KEY =
      "9a4b35e86f4260bf74eeea7ef47a40b26d2ded096853eb61a7d87bd86920e0690000";

  private static final String ORDER_TXOUT =
      "041d70919d457eac2f4e68d6835f8643852b51f7eecc7a2a9cd31d0944b24b0084e2ad0016a24b636f6e737472"
          + "7563746f7200466669656c647380";

  private static final String ORDER_DATUM = "a24b636f6e7374727563746f7200466669656c647380";

  private static final LedgerSnapshotReader.Limits LIMITS =
      new LedgerSnapshotReader.Limits(
          1 << 20, 1 << 20, 100, 1 << 16, 1 << 16, 100, 1 << 16, 1 << 16);

  @Test
  void aRealDatumWithARepeatedMapKeyDecodesVerbatim() throws IOException {
    // Accepted, and exposed as the exact on-chain bytes: both (0 -> 0) and (0 -> 1), in order.
    assertArrayEquals(HEX.parseHex("bf00000001ff"), inlineDatum(DUP_KEY, DUP_TXOUT));
  }

  @Test
  void aRealDatumWithOutOfOrderMapKeysKeepsItsEntryOrder() throws IOException {
    // Exposed verbatim, so the entry order is the on-chain order.
    assertArrayEquals(HEX.parseHex(ORDER_DATUM), inlineDatum(ORDER_KEY, ORDER_TXOUT));
  }

  @Test
  void anEmptyBignumMagnitudeIsAcceptedAsUpstreamReadsIt() throws IOException {
    // Enterprise address, 1 ADA-ish coin, inline datum c2 40 (tag 2, empty magnitude) = I 0.
    String txout =
        "04"
            + "1d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf"
            + "0200eedd01"
            + "02c240";
    assertArrayEquals(HEX.parseHex("c240"), inlineDatum(DUP_KEY, txout)); // accepted, verbatim
  }

  @Test
  void verbatimExposureStillRefusesMalformedDatums() throws IOException {
    // Passing bytes through must not skip validation: a text string is not Plutus data, a
    // truncated item is not CBOR, and trailing bytes are not one item.
    String prefix =
        "04" + "1d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf" + "0200eedd01";
    for (String datum : new String[] {"026161", "028201", "020000"}) {
      assertThrows(
          LedgerSnapshotReader.SnapshotFormatException.class,
          () -> inlineDatum(DUP_KEY, prefix + datum),
          "datum " + datum);
    }
  }

  private byte[] inlineDatum(String keyHex, String txoutHex) throws IOException {
    byte[] table =
        new CborWriter()
            .writeArrayHeader(1)
            .writeMapHeader(1)
            .writeBytes(HEX.parseHex(keyHex))
            .writeBytes(HEX.parseHex(txoutHex))
            .toByteArray();
    Path root = temp.resolve("s" + Math.abs((keyHex + txoutHex).hashCode()));
    Files.createDirectories(root.resolve("tables"));
    byte[] state = state();
    Files.write(root.resolve("state"), state);
    Files.write(root.resolve("tables/tvar"), table);
    Files.writeString(
        root.resolve("meta"),
        "{\"backend\":\"utxohd-mem\",\"checksum\":" + crc32(state) + ",\"tablesCodecVersion\":1}");
    try (LedgerSnapshotReader reader = LedgerSnapshotReader.open(root, 0, LIMITS);
        LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
      LedgerSnapshotReader.Output output = cursor.next();
      assertFalse(cursor.hasNext());
      assertEquals(HEX.parseHex(keyHex).length, 34);
      return ((LedgerSnapshotReader.InlineDatum) output.datum()).cbor();
    }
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
