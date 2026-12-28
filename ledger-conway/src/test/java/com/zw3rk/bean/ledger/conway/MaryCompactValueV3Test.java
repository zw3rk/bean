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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Snapshot encoding v3 (cardano-node 12.0.0) CompactValue: the sequential {@code packMultiAssetM}
 * rep (cardano-ledger {@code 61438f02}, {@code Mary/Value.hs:535,814-926}) — a length-prefixed rep
 * with NO asset-count field; per policy (descending) a 28-byte id + asset count; per asset
 * (descending) a header byte (name length in the top 6 bits, quantity width code 0/1/2/3 → 1/2/4/8
 * bytes in the bottom 2), the little-endian quantity, then the name. The two fixtures are the
 * first two entries of the real Preview {@code 131742700/tables} (epoch 1525), byte for byte; each
 * must decode to the exact end of its slice with the inline datum intact.
 */
final class MaryCompactValueV3Test {

  private static final HexFormat HEX = HexFormat.of();

  // Entry 0 of 131742700/tables: tag 4 (inline datum), 29-byte addr, value tag 1, coin 1448160,
  // repLen 64 = 1 policy + 28-byte policy + 1 asset (header 0x80: 32-byte name, 1-byte qty = 1),
  // then a 34-byte inline datum. 135 bytes total.
  private static final String ENTRY0 =
      "041d70bbaf8ca900440d2bf53afe3697d041392cb3cac4bc509ada17b8f8da01d8b1604001e3865ada8b457dcf10524e600158d6a1a15a8f3d51c117f4fbbf6b810180016cfb0d04d2c8cd2e094e06e1416d9516de43f2f297d7c2070a19077466772066225820cc54e3d1fa5cccde13ea321d7170d8f1a4c7946d2ee8389a542d1d673e714280";
  private static final String ENTRY0_ADDR = "70bbaf8ca900440d2bf53afe3697d041392cb3cac4bc509ada17b8f8da";
  private static final String ENTRY0_POLICY =
      "e3865ada8b457dcf10524e600158d6a1a15a8f3d51c117f4fbbf6b81";
  private static final String ENTRY0_NAME =
      "6cfb0d04d2c8cd2e094e06e1416d9516de43f2f297d7c2070a19077466772066";
  private static final String ENTRY0_DATUM =
      "5820cc54e3d1fa5cccde13ea321d7170d8f1a4c7946d2ee8389a542d1d673e714280";

  // Entry 1: tag 4, coin 1926570, repLen 39 = 1 policy + 1 asset (header 0x12: 4-byte name,
  // 4-byte qty 0x2e850459 = 780469337, name "USDC"), then a 196-byte inline datum. 273 bytes.
  private static final String ENTRY1 =
      "041d704ab17afc9a19a4f06b6fe229f9501e727d3968bff03acb1a8f86acf501f5cb2a27017c833f1eb9b70c2e700d028e0ee28d421edad2af4222061be525382d01125904852e555344438144d8799fd8799f581c7c833f1eb9b70c2e700d028e0ee28d421edad2af4222061be525382d4455534443ffd8799f4040ffd8799f581c7c833f1eb9b70c2e700d028e0ee28d421edad2af4222061be525382d514144415f555344435f4944454e54495459ff1903e31b0011460f3a1407cd1b002386f26fc10000581cbfd59e8bb9d6448f58f46c34379ad913989ecfd6413d3da40d016d72d8799f581c473cae93b0651c74e06e5506cf55f1821514c6bbfc7e42556e2bae31ff1a2e8504591a002f131bff";
  private static final String ENTRY1_ADDR = "704ab17afc9a19a4f06b6fe229f9501e727d3968bff03acb1a8f86acf5";
  private static final String ENTRY1_POLICY =
      "7c833f1eb9b70c2e700d028e0ee28d421edad2af4222061be525382d";

  private static BigInteger quantityOf(MultiAsset ma, byte[] policy, byte[] name) {
    return ma.quantities().get(new AssetId(policy, name));
  }

  /** The value starts after tag(1) + VarLen addrLen(1) + 29-byte addr in both real entries. */
  private static Transaction.Value decodeValueAt(byte[] txOut, boolean v3, long[] posOut) {
    long[] pos = {31};
    Transaction.Value v = MaryCompactValue.decodeValue(MemorySegment.ofArray(txOut), pos, v3);
    posOut[0] = pos[0];
    return v;
  }

  private static void assertDatumToEnd(byte[] txOut, long valueEnd, byte[] expectedDatum) {
    // Tag-4 appendix: BinaryData = VarLen length + plutus_data CBOR, ending exactly at the slice end.
    long[] p = {valueEnd};
    long len = 0;
    int b;
    do {
      b = txOut[(int) p[0]++] & 0xFF;
      len = (len << 7) | (b & 0x7F);
    } while ((b & 0x80) != 0);
    assertEquals(expectedDatum.length, len, "inline datum length");
    assertEquals(txOut.length, p[0] + len, "datum ends exactly at the entry end (0 trailing)");
    assertArrayEquals(
        expectedDatum, Arrays.copyOfRange(txOut, (int) p[0], (int) (p[0] + len)));
  }

  @Test
  void realPreviewEntry0DecodesExactly() {
    byte[] txOut = HEX.parseHex(ENTRY0);
    assertEquals(135, txOut.length);
    long[] pos = {0};
    Transaction.Value v = decodeValueAt(txOut, true, pos);
    assertEquals(1_448_160, v.coin());
    assertEquals(100, pos[0], "value ends where the inline datum begins");
    assertEquals(1, v.multiAsset().quantities().size());
    assertEquals(
        BigInteger.ONE,
        quantityOf(v.multiAsset(), HEX.parseHex(ENTRY0_POLICY), HEX.parseHex(ENTRY0_NAME)));
    assertDatumToEnd(txOut, pos[0], HEX.parseHex(ENTRY0_DATUM));

    UtxoEntry entry =
        MemPackTxOut.toUtxoEntry(
            MemorySegment.ofArray(txOut), 0, PlutusLanguageTag.SnapshotEra.DIJKSTRA, true);
    assertEquals(1_448_160, entry.coin());
    assertEquals(
        BigInteger.ONE,
        quantityOf(entry.assets(), HEX.parseHex(ENTRY0_POLICY), HEX.parseHex(ENTRY0_NAME)));
    assertArrayEquals(
        HEX.parseHex(ENTRY0_ADDR), MemPackTxOut.addressOf(MemorySegment.ofArray(txOut), 0));
    assertTrue(entry.datum() != null, "inline datum preserved");
  }

  @Test
  void realPreviewEntry1DecodesExactly() {
    byte[] txOut = HEX.parseHex(ENTRY1);
    assertEquals(273, txOut.length);
    long[] pos = {0};
    Transaction.Value v = decodeValueAt(txOut, true, pos);
    assertEquals(1_926_570, v.coin());
    assertEquals(75, pos[0], "value ends where the inline datum begins");
    assertEquals(1, v.multiAsset().quantities().size());
    assertEquals(
        BigInteger.valueOf(780_469_337),
        quantityOf(
            v.multiAsset(), HEX.parseHex(ENTRY1_POLICY), "USDC".getBytes(StandardCharsets.US_ASCII)));
    // The datum is the remaining 198 bytes: VarLen(0x81 0x44) = 196 + 196 datum bytes.
    assertEquals(0x81, txOut[75] & 0xFF);
    assertEquals(0x44, txOut[76] & 0xFF);
    assertEquals(273, 77 + 196);
    assertArrayEquals(
        HEX.parseHex("d8799f"), Arrays.copyOfRange(txOut, 77, 80), "datum CBOR head intact");

    UtxoEntry entry =
        MemPackTxOut.toUtxoEntry(
            MemorySegment.ofArray(txOut), 0, PlutusLanguageTag.SnapshotEra.DIJKSTRA, true);
    assertEquals(1_926_570, entry.coin());
    assertEquals(
        BigInteger.valueOf(780_469_337),
        quantityOf(
            entry.assets(),
            HEX.parseHex(ENTRY1_POLICY),
            "USDC".getBytes(StandardCharsets.US_ASCII)));
    assertArrayEquals(
        HEX.parseHex(ENTRY1_ADDR), MemPackTxOut.addressOf(MemorySegment.ofArray(txOut), 0));
    assertTrue(entry.datum() != null, "inline datum preserved");
  }

  @Test
  void legacyLayoutRefusesTheV3Bytes() {
    // The exact live failure: count 64/39 read from the rep-length byte does not fit the rep.
    for (String hex : List.of(ENTRY0, ENTRY1)) {
      byte[] txOut = HEX.parseHex(hex);
      assertThrows(
          IllegalStateException.class,
          () -> decodeValueAt(txOut, false, new long[1]),
          "v1/v2 layout must not silently misread v3 bytes");
    }
  }

  @Test
  void adaOnlyValueIsIdenticalInBothLayouts() {
    ByteArrayOutputStream blob = new ByteArrayOutputStream();
    blob.write(0);
    writeVarLen(blob, 2_000_000);
    for (boolean v3 : List.of(false, true)) {
      long[] pos = {0};
      Transaction.Value v =
          MaryCompactValue.decodeValue(MemorySegment.ofArray(blob.toByteArray()), pos, v3);
      assertEquals(2_000_000, v.coin());
      assertTrue(v.multiAsset().isEmpty());
      assertEquals(blob.size(), pos[0]);
    }
  }

  private record AssetSpec(byte[] name, BigInteger qty, int widthCode) {}

  private static byte[] policy(int fill) {
    byte[] p = new byte[28];
    Arrays.fill(p, (byte) fill);
    return p;
  }

  /** Build a v3 rep: policies and assets in the given (descending) order, explicit widths. */
  private static byte[] repV3(List<byte[]> policies, List<List<AssetSpec>> assetsByPolicy) {
    ByteArrayOutputStream rep = new ByteArrayOutputStream();
    writeVarLen(rep, policies.size());
    for (int i = 0; i < policies.size(); i++) {
      rep.writeBytes(policies.get(i));
      List<AssetSpec> assets = assetsByPolicy.get(i);
      writeVarLen(rep, assets.size());
      for (AssetSpec a : assets) {
        int qtyBytes = 1 << a.widthCode();
        rep.write((a.name().length << 2) | a.widthCode());
        for (int k = 0; k < qtyBytes; k++) {
          rep.write(a.qty().shiftRight(8 * k).intValue() & 0xFF); // little-endian
        }
        rep.writeBytes(a.name());
      }
    }
    return rep.toByteArray();
  }

  private static byte[] valueV3(long coin, byte[] rep) {
    ByteArrayOutputStream blob = new ByteArrayOutputStream();
    blob.write(1);
    writeVarLen(blob, coin);
    writeVarLen(blob, rep.length);
    blob.writeBytes(rep);
    return blob.toByteArray();
  }

  @Test
  void syntheticMultiPolicyMultiAssetAllWidths() {
    byte[] pHi = policy(0x22);
    byte[] pLo = policy(0x11);
    BigInteger u64Max = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    byte[] rep =
        repV3(
            List.of(pHi, pLo),
            List.of(
                List.of(
                    new AssetSpec("ZZZ".getBytes(StandardCharsets.US_ASCII), BigInteger.valueOf(255), 0),
                    new AssetSpec(
                        "AAA".getBytes(StandardCharsets.US_ASCII), BigInteger.valueOf(65_535), 1)),
                List.of(
                    // "MID" > "" descending; MID uses a non-minimal 8-byte width, "" carries
                    // qty 2^64-1 (above 2^63-1: must decode unsigned, never negative).
                    new AssetSpec(
                        "MID".getBytes(StandardCharsets.US_ASCII), BigInteger.valueOf(5), 3),
                    new AssetSpec(new byte[0], u64Max, 3))));
    byte[] blob = valueV3(1_234_567, rep);
    long[] pos = {0};
    Transaction.Value v = MaryCompactValue.decodeValue(MemorySegment.ofArray(blob), pos, true);
    assertEquals(1_234_567, v.coin());
    assertEquals(blob.length, pos[0], "cursor advanced past the whole value");
    assertEquals(4, v.multiAsset().quantities().size());
    assertEquals(
        BigInteger.valueOf(255),
        quantityOf(v.multiAsset(), pHi, "ZZZ".getBytes(StandardCharsets.US_ASCII)));
    assertEquals(
        BigInteger.valueOf(65_535),
        quantityOf(v.multiAsset(), pHi, "AAA".getBytes(StandardCharsets.US_ASCII)));
    assertEquals(
        BigInteger.valueOf(5),
        quantityOf(v.multiAsset(), pLo, "MID".getBytes(StandardCharsets.US_ASCII)));
    assertEquals(u64Max, quantityOf(v.multiAsset(), pLo, new byte[0]), "empty name, max qty");
  }

  @Test
  void tag5DatumHashAndRefScriptFollowTheV3Value() {
    // Tag 5 appendix (unchanged between encodings): Datum sum, then Script. Only the value's rep
    // layout differs, so a v3 value must leave the cursor exactly on the datum tag.
    byte[] p1 = policy(0x44);
    byte[] rep =
        repV3(
            List.of(p1),
            List.of(
                List.of(
                    new AssetSpec(
                        "USDC".getBytes(StandardCharsets.US_ASCII), BigInteger.valueOf(686), 1))));
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(5); // TxOutCompactRefScript
    byte[] addr = HEX.parseHex(ENTRY1_ADDR);
    writeVarLen(out, addr.length);
    out.writeBytes(addr);
    out.writeBytes(valueV3(1_500_000, rep));
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 0x33);
    out.write(1); // Datum = DatumHash
    out.writeBytes(hash);
    out.write(1); // AlonzoScript = PlutusScript
    out.write(1); // Language PlutusV2 -> script_ref type 2
    byte[] body = HEX.parseHex("deadbeef");
    writeVarLen(out, body.length);
    out.writeBytes(body);

    byte[] cbor =
        MemPackTxOut.toConwayTxOut(
            MemorySegment.ofArray(out.toByteArray()), 0, PlutusLanguageTag.SnapshotEra.DIJKSTRA, true);
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(4, r.readMapHeader(), "{0: addr, 1: value, 2: datum_option, 3: script_ref}");
    assertEquals(0, r.readUInt());
    r.skipValue(); // address
    assertEquals(1, r.readUInt());
    r.skipValue(); // value [coin, {policy: {USDC: 686}}]
    assertEquals(2, r.readUInt());
    assertEquals(2, r.readArrayHeader()); // datum_option = [0, $hash]
    assertEquals(0, r.readUInt());
    assertArrayEquals(hash, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    assertEquals(3, r.readUInt());
    assertEquals(24, r.readTag()); // script_ref = #6.24(bstr .cbor script)
    CborReader script = new CborReader(r.readByteString());
    assertEquals(2, script.readArrayHeader()); // [2, plutus_v2 body]
    assertEquals(2, script.readUInt());
    assertArrayEquals(body, script.readByteString().toArray(ValueLayout.JAVA_BYTE));
  }

  @Test
  void malformedV3RepsAreRefused() {
    byte[] p1 = policy(0x22);
    byte[] p2 = policy(0x11);
    byte[] good =
        repV3(
            List.of(p1),
            List.of(
                List.of(
                    new AssetSpec("AAA".getBytes(StandardCharsets.US_ASCII), BigInteger.ONE, 0))));
    // Trailing byte inside the rep.
    byte[] trailing = Arrays.copyOf(good, good.length + 1);
    assertThrows(
        IllegalStateException.class,
        () -> MaryCompactValue.decodeRepV3(MemorySegment.ofArray(trailing), 0, trailing.length));
    // Policies ascending (writer stores descending).
    byte[] ascending =
        repV3(
            List.of(p2, p1),
            List.of(
                List.of(new AssetSpec(new byte[0], BigInteger.ONE, 0)),
                List.of(new AssetSpec(new byte[0], BigInteger.ONE, 0))));
    assertThrows(
        IllegalStateException.class,
        () -> MaryCompactValue.decodeRepV3(MemorySegment.ofArray(ascending), 0, ascending.length));
    // Duplicate asset name under one policy.
    byte[] dup =
        repV3(
            List.of(p1),
            List.of(
                List.of(
                    new AssetSpec("AAA".getBytes(StandardCharsets.US_ASCII), BigInteger.ONE, 0),
                    new AssetSpec("AAA".getBytes(StandardCharsets.US_ASCII), BigInteger.ONE, 0))));
    assertThrows(
        IllegalStateException.class,
        () -> MaryCompactValue.decodeRepV3(MemorySegment.ofArray(dup), 0, dup.length));
    // Asset-name length 33 in the header (writer max is 32).
    ByteArrayOutputStream longName = new ByteArrayOutputStream();
    writeVarLen(longName, 1);
    longName.writeBytes(p1);
    writeVarLen(longName, 1);
    longName.write((33 << 2) | 0);
    longName.write(1);
    longName.writeBytes(new byte[33]);
    byte[] longNameBytes = longName.toByteArray();
    assertThrows(
        IllegalStateException.class,
        () ->
            MaryCompactValue.decodeRepV3(
                MemorySegment.ofArray(longNameBytes), 0, longNameBytes.length));
    // Truncated quantity: header promises 8 quantity bytes + name, rep ends early.
    ByteArrayOutputStream trunc = new ByteArrayOutputStream();
    writeVarLen(trunc, 1);
    trunc.writeBytes(p1);
    writeVarLen(trunc, 1);
    trunc.write((1 << 2) | 3);
    trunc.writeBytes(new byte[] {1, 2});
    byte[] truncBytes = trunc.toByteArray();
    assertThrows(
        IllegalStateException.class,
        () ->
            MaryCompactValue.decodeRepV3(MemorySegment.ofArray(truncBytes), 0, truncBytes.length));
  }

  /** MemPack VarLen: base-128, most-significant 7-bit group first, high bit continues. */
  private static void writeVarLen(ByteArrayOutputStream out, long v) {
    java.util.List<Integer> groups = new java.util.ArrayList<>();
    do {
      groups.add((int) (v & 0x7F));
      v >>>= 7;
    } while (v != 0);
    for (int i = 0; i < groups.size(); i++) {
      int g = groups.get(groups.size() - 1 - i);
      out.write(i < groups.size() - 1 ? (g | 0x80) : g);
    }
  }
}
