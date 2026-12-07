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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** Semantic/canonical tests for the package-private MemPack and nested-CBOR decoder. */
final class LedgerSnapshotCodecTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String ENTERPRISE =
      "1d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf02";

  @Test
  void exposesInlineDatumVerbatimInsteadOfReEncodingIt() {
    // Inline datum [_ 0] in its non-canonical/indefinite on-chain encoding: upstream keeps these
    // exact bytes (BinaryData), and the datum hash is Blake2b-256 of them, so they pass through.
    byte[] memPack = HEX.parseHex("04" + ENTERPRISE + "0001" + "049f1800ff");
    LedgerSnapshotReader.Output output = LedgerSnapshotCodec.decodeOutput(memPack, 0, generous());
    LedgerSnapshotReader.InlineDatum datum = (LedgerSnapshotReader.InlineDatum) output.datum();

    assertArrayEquals(HEX.parseHex("9f1800ff"), datum.cbor());
    assertFalse(contains(output.canonicalTxOutCbor(), HEX.parseHex("d818428100")));
    assertTrue(contains(output.canonicalTxOutCbor(), HEX.parseHex("d818449f1800ff")));
  }

  @Test
  void preservesExactReferenceScriptBytesAndExposesKnownHashes() {
    // Native script [_ 0, 0] uses an indefinite array + wide uint in MemPack.
    byte[] nativeMemPack = HEX.parseHex("05" + ENTERPRISE + "0001" + "00" + "00" + "059f180000ff");
    LedgerSnapshotReader.Output nativeOutput =
        LedgerSnapshotCodec.decodeOutput(nativeMemPack, 0, generous());
    LedgerSnapshotReader.NativeScript nativeScript =
        (LedgerSnapshotReader.NativeScript) nativeOutput.referenceScript().orElseThrow();
    assertArrayEquals(HEX.parseHex("9f180000ff"), nativeScript.cbor());
    assertArrayEquals(
        HEX.parseHex("40999155e3ab18430109e2c2175dc5472c18b86ebd5028a6e5823463"),
        nativeScript.scriptHash());
    byte[] exposedNativeHash = nativeScript.scriptHash();
    exposedNativeHash[0] ^= 0x7F;
    assertArrayEquals(
        HEX.parseHex("40999155e3ab18430109e2c2175dc5472c18b86ebd5028a6e5823463"),
        nativeScript.scriptHash());
    assertTrue(contains(nativeOutput.canonicalTxOutCbor(), HEX.parseHex("9f180000ff")));

    byte[] body = HEX.parseHex("00010203ff");
    String[] expectedHashes = {
      "5e80a20ec5e08ae23e5a33ddd97cf80c35e1d17f4b4822811a01842f",
      "d56fa9030debd59b33f74c10a54a193f9541178fb1f02dc1f29cc076",
      "0afa8f333da105e7df936c5b6fbd15aa5ebf7cf39534ca9ef0bd5a59"
    };
    for (int language = 0; language < 3; language++) {
      byte[] plutusMemPack =
          concat(
              HEX.parseHex(
                  "05"
                      + ENTERPRISE
                      + "0001"
                      + "00"
                      + "01"
                      + String.format("%02x", language)
                      + "05"),
              body);
      LedgerSnapshotReader.Output plutusOutput =
          LedgerSnapshotCodec.decodeOutput(plutusMemPack, 0, generous());
      LedgerSnapshotReader.PlutusScript script =
          (LedgerSnapshotReader.PlutusScript) plutusOutput.referenceScript().orElseThrow();
      assertEquals(LedgerSnapshotReader.PlutusLanguage.values()[language], script.language());
      assertArrayEquals(body, script.bytes());
      assertArrayEquals(HEX.parseHex(expectedHashes[language]), script.scriptHash());
      byte[] exposedHash = script.scriptHash();
      exposedHash[0] ^= 0x7F;
      assertArrayEquals(HEX.parseHex(expectedHashes[language]), script.scriptHash());
    }
  }

  @Test
  void decodesUnsigned64QuantitySortsAssetsAndUsesCanonicalUint64() {
    byte[] policyA = filled(0x01, 28);
    byte[] policyB = filled(0x02, 28);
    byte[] value =
        multiAssetValue(
            9,
            new AssetFixture(policyB, new byte[] {2}, 1),
            new AssetFixture(policyA, new byte[] {1}, -1L)); // unsigned 2^64-1
    byte[] memPack = concat(HEX.parseHex("00" + ENTERPRISE), value);
    LedgerSnapshotReader.Output output = LedgerSnapshotCodec.decodeOutput(memPack, 0, generous());

    assertEquals(2, output.assets().size());
    assertArrayEquals(policyA, output.assets().get(0).policyId());
    assertEquals(
        BigInteger.TWO.pow(64).subtract(BigInteger.ONE), output.assets().get(0).quantity());
    assertArrayEquals(policyB, output.assets().get(1).policyId());
    assertTrue(
        contains(output.canonicalTxOutCbor(), HEX.parseHex("1bffffffffffffffff")),
        "u64 quantities remain canonical uint64, never bignum");
    assertFalse(contains(output.canonicalTxOutCbor(), new byte[] {(byte) 0xC2}));
  }

  @Test
  void rejectsUnknownNestedTagsTruncationAndVarintOverflow() {
    byte[] unknownDatum = HEX.parseHex("05" + ENTERPRISE + "0001" + "03");
    byte[] unknownScript = HEX.parseHex("05" + ENTERPRISE + "0001" + "00" + "02");
    byte[] unknownLanguage = HEX.parseHex("05" + ENTERPRISE + "0001" + "00" + "0103" + "00");
    byte[] truncatedDatum = HEX.parseHex("01" + ENTERPRISE + "0001" + "11".repeat(31));
    byte[] overflowAddressLen = concat(new byte[] {0}, filled(0xFF, 10), new byte[] {0});

    for (byte[] malformed :
        new byte[][] {
          unknownDatum, unknownScript, unknownLanguage, truncatedDatum, overflowAddressLen
        }) {
      assertThrows(
          LedgerSnapshotCodec.DecodeException.class,
          () -> LedgerSnapshotCodec.decodeOutput(malformed, 0, generous()));
    }
  }

  @Test
  void rejectsAssetCountValueDatumAndScriptLimitsBeforePublishingOutput() {
    byte[] oneAsset =
        concat(
            HEX.parseHex("00" + ENTERPRISE),
            multiAssetValue(1, new AssetFixture(filled(1, 28), new byte[0], 1)));
    assertThrows(
        LedgerSnapshotCodec.DecodeException.class,
        () ->
            LedgerSnapshotCodec.decodeOutput(
                oneAsset,
                0,
                new LedgerSnapshotReader.Limits(
                    1 << 20, 1 << 20, 1, 1 << 16, 1 << 16, 0, 1 << 16, 1 << 16)));

    LedgerSnapshotReader.Limits tinyValue =
        new LedgerSnapshotReader.Limits(1 << 20, 1 << 20, 1, 1 << 16, 1, 10, 1 << 16, 1 << 16);
    assertThrows(
        LedgerSnapshotCodec.DecodeException.class,
        () -> LedgerSnapshotCodec.decodeOutput(oneAsset, 0, tinyValue));
  }

  @Test
  void returnedArraysAndCollectionsAreOwnedAndImmutable() {
    byte[] memPack = HEX.parseHex("01" + ENTERPRISE + "0001" + "44".repeat(32));
    LedgerSnapshotReader.Output output = LedgerSnapshotCodec.decodeOutput(memPack, 0, generous());
    byte[] address = output.address();
    address[0] ^= 1;
    assertNotSameContents(address, output.address());
    byte[] txId = output.reference().transactionId();
    txId[0] ^= 1;
    assertNotSameContents(txId, output.reference().transactionId());
    assertThrows(UnsupportedOperationException.class, () -> output.assets().clear());
    LedgerSnapshotReader.DatumHash hash = (LedgerSnapshotReader.DatumHash) output.datum();
    byte[] hashBytes = hash.hash();
    hashBytes[0] ^= 1;
    assertNotSameContents(hashBytes, hash.hash());
  }

  private static LedgerSnapshotReader.Limits generous() {
    return new LedgerSnapshotReader.Limits(
        1 << 20, 1 << 20, 100, 1 << 16, 1 << 16, 100, 1 << 16, 1 << 16);
  }

  private record AssetFixture(byte[] policy, byte[] name, long quantityBits) {}

  private static byte[] multiAssetValue(long coin, AssetFixture... assets) {
    int n = assets.length;
    int header = 12 * n;
    int policiesStart = header;
    int namesStart = policiesStart + 28 * n;
    int namesLength = Arrays.stream(assets).mapToInt(a -> a.name().length).sum();
    ByteBuffer rep = ByteBuffer.allocate(namesStart + namesLength).order(ByteOrder.nativeOrder());
    int nameOffset = namesStart;
    for (int i = 0; i < n; i++) {
      rep.putLong(8 * i, assets[i].quantityBits());
      rep.putShort(8 * n + 2 * i, (short) (policiesStart + 28 * i));
      rep.putShort(10 * n + 2 * i, (short) nameOffset);
      rep.position(policiesStart + 28 * i);
      rep.put(assets[i].policy());
      rep.position(nameOffset);
      rep.put(assets[i].name());
      nameOffset += assets[i].name().length;
    }
    return concat(new byte[] {1}, varLen(coin), varLen(n), varLen(rep.capacity()), rep.array());
  }

  private static byte[] varLen(long value) {
    byte[] result = new byte[10];
    int position = result.length;
    result[--position] = (byte) (value & 0x7F);
    value >>>= 7;
    while (value != 0) {
      result[--position] = (byte) (0x80 | (value & 0x7F));
      value >>>= 7;
    }
    return Arrays.copyOfRange(result, position, result.length);
  }

  private static boolean contains(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return true;
    }
    return false;
  }

  private static void assertNotSameContents(byte[] changed, byte[] original) {
    assertFalse(Arrays.equals(changed, original));
  }

  private static byte[] filled(int value, int length) {
    byte[] result = new byte[length];
    Arrays.fill(result, (byte) value);
    return result;
  }

  private static byte[] concat(byte[]... arrays) {
    int length = Arrays.stream(arrays).mapToInt(a -> a.length).sum();
    byte[] result = new byte[length];
    int offset = 0;
    for (byte[] array : arrays) {
      System.arraycopy(array, 0, result, offset, array.length);
      offset += array.length;
    }
    return result;
  }

  // AD96: the CompactValue u16 offsets are little-endian like the Word64s, on any JVM host order.
  @Test
  void ad96_u16NativeIsLittleEndian() throws Exception {
    java.lang.reflect.Method m =
        LedgerSnapshotCodec.class.getDeclaredMethod("u16Native", MemorySegment.class, long.class);
    m.setAccessible(true);
    MemorySegment seg = MemorySegment.ofArray(new byte[] {0x34, 0x12, (byte) 0xff, 0x01});
    assertEquals(0x1234, (int) m.invoke(null, seg, 0L));
    assertEquals(0x01ff, (int) m.invoke(null, seg, 2L)); // offsets above 255 keep both bytes
  }

  @SuppressWarnings("unused")
  private static byte[] bytes(MemorySegment segment) {
    return segment.toArray(ValueLayout.JAVA_BYTE);
  }
}
