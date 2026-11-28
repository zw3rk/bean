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

import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Packs a typed {@link UtxoEntry} into the MemPack {@code BabbageTxOut} bytes the stock node
 * holds. The round-trip tests close the loop against the real Preview snapshot vectors in {@link
 * MemPackTxOutTest}: {@code pack(toUtxoEntry(bytes))} must be the same bytes — the decoder and
 * the packer independently invert each other. The hand-derived tests pin the constructor choice
 * ({@code mkTxOut}, {@code Babbage/TxOut.hs:411-455}) and the VarLen form.
 */
final class MemPackTxOutPackerTest {

  private static final HexFormat HEX = HexFormat.of();

  // Real Preview snapshot vectors (copied from MemPackTxOutTest — the decode side owns them).
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");

  private static final byte[] TAG2 =
      HEX.parseHex(
          "02015691d68ad87582fc89b9ac43fd0227cfa4108efb791b9987b290a9ba"
              + "85b06c5a4edd9c1b857a1b55106ee40191bb091025984a9d01000000f68597d600c99f00");

  private static final byte[] TAG1_DH =
      HEX.parseHex(
          "011d70c1649d5aaf546e9095318ed799e94df0c5fe2e6aa1c3e5007431ba2200"
              + "d6a7ae40b9bf1bd610bcfb528b4abb71e9c7324c15e094a29c41fe35397e633fdc52d1f4");

  private static final byte[] TAG4_INLINE =
      HEX.parseHex(
          "041d70bbaf8ca900440d2bf53afe3697d041392cb3cac4bc509ada17b8f8da01d8b1600148"
              + "01000000000000000c002800e3865ada8b457dcf10524e600158d6a1a15a8f3d51c117f4fbbf"
              + "6b816cfb0d04d2c8cd2e094e06e1416d9516de43f2f297d7c2070a190774667720662258"
              + "20cc54e3d1fa5cccde13ea321d7170d8f1a4c7946d2ee8389a542d1d673e714280");

  private static final String ENTERPRISE =
      "1d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf";
  private static final String ADA_VALUE = "0200eedd01";
  private static final String INLINE_DATUM_RAW =
      "d8799f581c03bfc3d112f31793709713caadbe006e9e5049795c5ac4a1ef4e0393"
          + "53436c75622066726f6d204175746f2054657374061901f41901900118641917701a66c719431a000f4240ff";

  private static final byte[] TAG5_INLINE_V2 =
      HEX.parseHex("05" + ENTERPRISE + ADA_VALUE + "024d" + INLINE_DATUM_RAW + "0101050102030405");

  private static final byte[] TAG5_NODATUM_V3 =
      HEX.parseHex("05" + ENTERPRISE + ADA_VALUE + "00" + "010203aabbcc");

  private static final byte[] TAG5_DH_V1 =
      HEX.parseHex(
          "05"
              + ENTERPRISE
              + ADA_VALUE
              + "01"
              + "1111111111111111111111111111111111111111111111111111111111111111"
              + "010004deadbeef");

  private static final String NATIVE_SCRIPT =
      "830301818200581c2fbddf6456c21871a4eba1b2e684f59e4a14a5413de5d0243ef8d0e7";

  private static final byte[] TAG5_NODATUM_NATIVE =
      HEX.parseHex("05" + ENTERPRISE + ADA_VALUE + "00" + "00" + "24" + NATIVE_SCRIPT);

  private static final byte[] TAG5_DH_NATIVE =
      HEX.parseHex(
          "05"
              + ENTERPRISE
              + ADA_VALUE
              + "01"
              + "2222222222222222222222222222222222222222222222222222222222222222"
              + "00"
              + "24"
              + NATIVE_SCRIPT);

  /** (+) every real snapshot vector round-trips: pack(decode(bytes)) == bytes. */
  @Test
  void snapshotVectorsRoundTrip() {
    List<byte[]> vectors =
        List.of(
            TAG0,
            TAG2,
            TAG1_DH,
            TAG4_INLINE,
            TAG5_INLINE_V2,
            TAG5_NODATUM_V3,
            TAG5_DH_V1,
            TAG5_NODATUM_NATIVE,
            TAG5_DH_NATIVE);
    for (byte[] vector : vectors) {
      UtxoEntry entry = MemPackTxOut.toUtxoEntry(MemorySegment.ofArray(vector), 0);
      assertArrayEquals(
          vector,
          MemPackTxOutPacker.pack(entry, 0),
          "round-trip failed for tag " + vector[0]);
    }
  }

  /**
   * (+) a base ada-only output with no datum/script compacts to tag 2: stake tag, payment hash,
   * Addr28Extra, coin. Hand-derived from {@code mkTxOut} + {@code encodeAddress28}.
   */
  @Test
  void adaOnlyBasePacksToTag2() {
    byte[] payHash = filled(28, 0x09);
    byte[] stakeHash = filled(28, 0x07);
    UtxoEntry entry =
        new UtxoEntry(
            5_000_000L,
            new Credential(false, payHash),
            new Credential(false, stakeHash),
            new MultiAsset(Map.of()),
            null,
            null,
            null,
            null,
            0,
            new Addresses.PaymentAddress.Shelley(new Credential(false, payHash), null));

    byte[] packed = MemPackTxOutPacker.pack(entry, 1);
    // 02 | stakeTag 01 (key) | stakeHash | Addr28Extra | 00 | VarLen(5000000)
    // Addr28Extra: LE(w0..w2 = BE groups) then LE((BE(last4) << 32) | (net << 1) | keyBit);
    // w3 for payHash 09*28, network 1, key = 0x0909090900000003 LE = 0300000009090909.
    String addr28 = "09".repeat(24) + "0300000009090909";
    assertEquals(
        "02" + "01" + "07".repeat(28) + addr28 + "00" + "82b19640",
        HEX.formatHex(packed));
  }

  /** (+) the VarLen form is minimal big-endian base-128 (zero is one zero byte). */
  @Test
  void varLenIsMinimalBase128() {
    assertEquals("00", hexVarLen(0L));
    assertEquals("7f", hexVarLen(127L));
    assertEquals("8100", hexVarLen(128L));
    assertEquals("822c", hexVarLen(300L));
    assertEquals("8fffffff7f", hexVarLen(0xFFFFFFFFL));
  }

  /**
   * (+) a bootstrap (Byron) entry packs to tag 0 with the full address envelope as its
   * CompactAddr — upstream's general form (Babbage/TxOut.hs:453-461). Tags 6/7 were a bean
   * extension upstream rejects, so they must never be emitted.
   */
  @Test
  void bootstrapAddressPacksToTag0() {
    byte[] root = filled(28, 0x11);
    byte[] attrs = HEX.parseHex("a0"); // definite empty attribute map
    UtxoEntry entry = byronEntry(1_234_567L, root, attrs, 0, 1);

    byte[] packed = MemPackTxOutPacker.pack(entry, 1);
    assertEquals(0, packed[0] & 0xFF, "Byron entry must use the general tag 0");
    assertArrayEquals(packed, MemPackTxOutPacker.pack(entry, 1), "packing is deterministic");

    // Re-parse the packed value with the strict decoder rules (definite lengths, shortest-form
    // type, verbatim attributes, CRC over the payload): every byte must verify independently.
    MemorySegment packedSeg = MemorySegment.ofArray(packed);
    long[] pos = {1};
    int addrLen = MemPackVarLen.length(packedSeg, pos, "ByronAddr");
    byte[] address = java.util.Arrays.copyOfRange(packed, (int) pos[0], (int) pos[0] + addrLen);
    pos[0] += addrLen;
    assertEquals(0, packedSeg.get(java.lang.foreign.ValueLayout.JAVA_BYTE, pos[0]++));
    assertEquals(
        1_234_567L, MemPackVarLen.word63(packedSeg, pos, "Byron CompactValue"));
    assertEquals(packed.length, pos[0], "no trailing bytes");
    com.zw3rk.bean.cbor.CborReader outer =
        new com.zw3rk.bean.cbor.CborReader(MemorySegment.ofArray(address));
    assertEquals(2, outer.readArrayHeader());
    byte[] payload =
        outer.readCborInCborDefinite().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    long crc = outer.readUInt();
    assertEquals(false, outer.hasRemaining(), "no trailing envelope bytes");
    java.util.zip.CRC32 check = new java.util.zip.CRC32();
    check.update(payload);
    assertEquals(check.getValue(), crc, "envelope CRC covers the payload");
    com.zw3rk.bean.cbor.CborReader inner =
        new com.zw3rk.bean.cbor.CborReader(MemorySegment.ofArray(payload));
    assertEquals(3, inner.readArrayHeader());
    assertArrayEquals(
        root,
        inner.readByteStringDefinite().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
    long attrsPos = inner.position();
    assertEquals(0, inner.readMapHeader(), "empty attribute map");
    assertArrayEquals(
        attrs,
        java.util.Arrays.copyOfRange(payload, (int) attrsPos, (int) inner.position()),
        "attributes round-trip verbatim");
    assertEquals(0, inner.readUInt(), "canonical address type");
    assertEquals(false, inner.hasRemaining(), "no trailing payload bytes");
  }

  /** (+) the tag-0 value is the ada-only CompactValue, and the entry round-trips. */
  @Test
  void bootstrapPackDecodeRoundTrip() {
    byte[] root = filled(28, 0x22);
    byte[] attrs = HEX.parseHex("a0");
    UtxoEntry entry = byronEntry(9_999L, root, attrs, 2, 1);

    byte[] packed = MemPackTxOutPacker.pack(entry, 1);
    assertEquals(0, packed[0] & 0xFF, "Byron entry must use the general tag 0");
    UtxoEntry back = MemPackTxOut.toUtxoEntry(MemorySegment.ofArray(packed), 1);
    assertEquals(9_999L, back.coin());
    // Bootstrap is a record of byte arrays (identity equality): compare field by field.
    Addresses.PaymentAddress.Bootstrap bootstrapped =
        (Addresses.PaymentAddress.Bootstrap) back.paymentAddress();
    assertArrayEquals(root, bootstrapped.root());
    assertArrayEquals(attrs, bootstrapped.attributesCbor());
    assertEquals(2, bootstrapped.addressType());
    assertEquals(1, bootstrapped.networkId());
    assertArrayEquals(packed, MemPackTxOutPacker.pack(back, 1), "pack(decode(pack)) is stable");
  }

  /** (+) a bootstrap entry carrying multi-assets packs to tag 0 and round-trips. */
  @Test
  void bootstrapWithAssetsPacksToTag0() {
    Map<AssetId, BigInteger> quantities =
        Map.of(new AssetId(filled(28, 0xAA), new byte[] {0x01}), BigInteger.valueOf(7));
    UtxoEntry entry =
        new UtxoEntry(
            2_000_000L,
            null,
            null,
            new MultiAsset(quantities),
            null,
            null,
            null,
            null,
            0,
            new Addresses.PaymentAddress.Bootstrap(filled(28, 0x11), HEX.parseHex("a0"), 0, 1));
    byte[] packed = MemPackTxOutPacker.pack(entry, 1);
    assertEquals(0, packed[0] & 0xFF, "multi-asset Byron entry is still tag 0");
    UtxoEntry back = MemPackTxOut.toUtxoEntry(MemorySegment.ofArray(packed), 1);
    assertEquals(2_000_000L, back.coin());
    assertEquals(quantities, back.assets().quantities());
    assertArrayEquals(packed, MemPackTxOutPacker.pack(back, 1), "pack(decode(pack)) is stable");
  }

  /** (+) a bootstrap entry carrying a datum hash packs to tag 1 and round-trips. */
  @Test
  void bootstrapWithDatumPacksToTag1() {
    byte[] dataHash = filled(32, 0x03);
    UtxoEntry entry =
        new UtxoEntry(
            5_000_000L,
            null,
            null,
            new MultiAsset(Map.of()),
            null,
            null,
            null,
            new Transaction.Output.OutputDatum(dataHash, null),
            0,
            new Addresses.PaymentAddress.Bootstrap(filled(28, 0x11), HEX.parseHex("a0"), 0, 1));
    byte[] packed = MemPackTxOutPacker.pack(entry, 1);
    assertEquals(1, packed[0] & 0xFF, "datum-carrying Byron entry must use tag 1");
    UtxoEntry back = MemPackTxOut.toUtxoEntry(MemorySegment.ofArray(packed), 1);
    assertEquals(5_000_000L, back.coin());
    assertArrayEquals(dataHash, back.datum().hash());
    assertArrayEquals(packed, MemPackTxOutPacker.pack(back, 1), "pack(decode(pack)) is stable");
  }

  /** (+) a bootstrap entry carrying a native reference script packs to tag 5 and round-trips. */
  @Test
  void bootstrapWithNativeScriptPacksToTag5() {
    byte[] rawScript = HEX.parseHex("820401"); // timelock InvalidBefore(1)
    WitnessSet.NativeScriptWitness witness =
        new WitnessSet.NativeScriptWitness(
            NativeScript.hashOf(rawScript), new NativeScript.InvalidBefore(1), rawScript);
    UtxoEntry entry =
        new UtxoEntry(
            5_000_000L,
            null,
            null,
            new MultiAsset(Map.of()),
            null,
            witness,
            null,
            null,
            rawScript.length,
            new Addresses.PaymentAddress.Bootstrap(filled(28, 0x11), HEX.parseHex("a0"), 0, 1));
    byte[] packed = MemPackTxOutPacker.pack(entry, 1);
    assertEquals(5, packed[0] & 0xFF, "script-carrying Byron entry must use tag 5");
    UtxoEntry back = MemPackTxOut.toUtxoEntry(MemorySegment.ofArray(packed), 1);
    assertEquals(5_000_000L, back.coin());
    assertArrayEquals(rawScript, back.referenceNativeScript().rawScript());
    assertArrayEquals(packed, MemPackTxOutPacker.pack(back, 1), "pack(decode(pack)) is stable");
  }

  private static UtxoEntry byronEntry(
      long coin, byte[] root, byte[] attrs, int addressType, int networkId) {
    return new UtxoEntry(
        coin,
        null,
        null,
        new MultiAsset(Map.of()),
        null,
        null,
        null,
        null,
        0,
        new Addresses.PaymentAddress.Bootstrap(root, attrs, addressType, networkId));
  }

  /**
   * (+) a multi-asset value packs the five regions: rows ascending by name, pid block, names
   * descending. One policy, names {@code a} (qty 5) and {@code b} (qty 7).
   */
  @Test
  void multiAssetRepHasFiveRegions() {
    byte[] payHash = filled(28, 0x09);
    Map<AssetId, BigInteger> quantities =
        Map.of(
            new AssetId(filled(28, 0xAA), new byte[] {0x62}),
            BigInteger.valueOf(7),
            new AssetId(filled(28, 0xAA), new byte[] {0x61}),
            BigInteger.valueOf(5));
    UtxoEntry entry =
        new UtxoEntry(
            2_000_000L,
            new Credential(false, payHash),
            null,
            new MultiAsset(quantities),
            null,
            null,
            null,
            null,
            0,
            new Addresses.PaymentAddress.Shelley(new Credential(false, payHash), null));

    byte[] packed = MemPackTxOutPacker.pack(entry, 0);
    // 00 | CompactAddr(VarLen 29 + enterprise addr) | 01 valueTag | VarLen coin | count | rep |
    // A: 5,7 LE | B: 24,24 LE | C: 53,52 LE | D: pid | E: "b","a".
    String rep =
        "0500000000000000" + "0700000000000000" // A: quantities 5, 7
            + "1800" + "1800" // B: pid offsets 24, 24
            + "3500" + "3400" // C: name offsets 53, 52
            + "aa".repeat(28) // D: the policy
            + "6261"; // E: names descending
    assertEquals(
        "00"
            + "1d"
            + "60"
            + "09".repeat(28)
            + "01" // value tag 1 = multi-asset
            + "fa8900" // VarLen(2000000)
            + "02" // two triples
            + "36" // VarLen(54) = rep length
            + rep,
        HEX.formatHex(packed));
  }

  /** (+) pack then decode preserves the value (decoder independently verified). */
  @Test
  void packDecodePreservesValue() {
    byte[] payHash = filled(28, 0x09);
    Map<AssetId, BigInteger> quantities =
        Map.of(
            new AssetId(filled(28, 0xAA), new byte[] {0x62}),
            BigInteger.valueOf(7),
            new AssetId(filled(28, 0xBB), new byte[] {}),
            BigInteger.valueOf(3));
    UtxoEntry entry =
        new UtxoEntry(
            2_000_000L,
            new Credential(false, payHash),
            null,
            new MultiAsset(quantities),
            null,
            null,
            null,
            null,
            0,
            new Addresses.PaymentAddress.Shelley(new Credential(false, payHash), null));

    byte[] packed = MemPackTxOutPacker.pack(entry, 0);
    UtxoEntry back = MemPackTxOut.toUtxoEntry(MemorySegment.ofArray(packed), 0);
    assertEquals(2_000_000L, back.coin());
    assertEquals(quantities, back.assets().quantities());
  }

  /** (-) a negative coin refuses rather than wrapping into a huge VarLen. */
  @Test
  void negativeCoinRefuses() {
    byte[] payHash = filled(28, 0x09);
    UtxoEntry entry =
        new UtxoEntry(
            -1L,
            new Credential(false, payHash),
            null,
            new MultiAsset(Map.of()),
            null,
            null,
            null,
            null,
            0,
            new Addresses.PaymentAddress.Shelley(new Credential(false, payHash), null));
    assertThrows(UnsupportedOperationException.class, () -> MemPackTxOutPacker.pack(entry, 0));
  }

  /** (-) an asset quantity outside Word64 refuses (the writer's integerToWord64 fails too). */
  @Test
  void oversizedQuantityRefuses() {
    byte[] payHash = filled(28, 0x09);
    Map<AssetId, BigInteger> quantities =
        Map.of(
            new AssetId(filled(28, 0xAA), new byte[] {0x01}),
            BigInteger.ONE.shiftLeft(64));
    UtxoEntry entry =
        new UtxoEntry(
            2_000_000L,
            new Credential(false, payHash),
            null,
            new MultiAsset(quantities),
            null,
            null,
            null,
            null,
            0,
            new Addresses.PaymentAddress.Shelley(new Credential(false, payHash), null));
    assertThrows(UnsupportedOperationException.class, () -> MemPackTxOutPacker.pack(entry, 0));
  }

  private static String hexVarLen(long value) {
    MemPackTxOutPacker.Buf out = new MemPackTxOutPacker.Buf();
    MemPackTxOutPacker.writeVarLen(out, value);
    return HEX.formatHex(out.bytes());
  }

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }
}
