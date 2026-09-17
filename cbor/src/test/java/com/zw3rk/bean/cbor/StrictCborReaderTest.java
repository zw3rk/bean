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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.StrictCborReader.DuplicateKeyPolicy;
import com.zw3rk.bean.cbor.StrictCborReader.UnknownKeyPolicy;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Accept/reject vectors for the {@link StrictCborReader} — the strict-decode facade the consensus
 * decoders (ledger-conway B1–B6) call to enforce CBOR integer domains, exact arity, keyed-map
 * grammar and complete input consumption. Every strict check has a positive vector (the valid
 * encoding decodes to the expected value) and a negative vector for each malformed / out-of-domain
 * / duplicate / short / long case. {@link CborReader}'s lenient reads are exercised elsewhere; this
 * suite pins only the strict additions.
 */
final class StrictCborReaderTest {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static StrictCborReader strict(String hex) {
    return strict(hex(hex));
  }

  private static StrictCborReader strict(byte[] bytes) {
    return new StrictCborReader(MemorySegment.ofArray(bytes));
  }

  // ─────────────────────────────── readUInt16Exact ───────────────────────────

  @Test
  void readUInt16ExactAcceptsInRangeValues() {
    assertEquals(0, strict("00").readUInt16Exact());
    assertEquals(23, strict("17").readUInt16Exact());
    assertEquals(24, strict("1818").readUInt16Exact());
    assertEquals(255, strict("18ff").readUInt16Exact());
    assertEquals(256, strict("190100").readUInt16Exact());
    assertEquals(65535, strict("19ffff").readUInt16Exact());
  }

  @Test
  void readUInt16ExactRejectsAboveRange() {
    assertThrows(CborException.class, () -> strict("1a00010000").readUInt16Exact()); // 65536
  }

  @Test
  void readUInt16ExactRejectsAliasingLowBitsOfALargeUint() {
    // 2^32 + 3 — its low 16 bits are 3, but the full argument is far out of the uint16 domain.
    assertThrows(CborException.class, () -> strict("1b0000000100000003").readUInt16Exact());
    // 2^64 - 1 (decodes to a negative long) must not slip through as a small unsigned.
    assertThrows(CborException.class, () -> strict("1bffffffffffffffff").readUInt16Exact());
  }

  @Test
  void readUInt16ExactRejectsWrongMajorTypeAndTruncation() {
    assertThrows(CborException.class, () -> strict("40").readUInt16Exact()); // byte string
    assertThrows(CborException.class, () -> strict("19ff").readUInt16Exact()); // truncated arg
  }

  // ─────────────────────────────── readUInt32Exact ───────────────────────────

  @Test
  void readUInt32ExactAcceptsInRangeValues() {
    assertEquals(0L, strict("00").readUInt32Exact());
    assertEquals(65536L, strict("1a00010000").readUInt32Exact());
    assertEquals(4294967295L, strict("1affffffff").readUInt32Exact()); // 2^32 - 1
  }

  @Test
  void readUInt32ExactRejectsAboveRangeAndAliasing() {
    assertThrows(CborException.class, () -> strict("1b0000000100000000").readUInt32Exact()); // 2^32
    assertThrows(CborException.class, () -> strict("1bffffffffffffffff").readUInt32Exact()); // huge
  }

  @Test
  void readUInt32ExactRejectsWrongMajorType() {
    assertThrows(CborException.class, () -> strict("20").readUInt32Exact()); // negative int
  }

  // ─────────────────────────────── readWord32 ────────────────────────────────

  @Test
  void readWord32AcceptsInRangeValues() {
    assertEquals(0, strict("00").readWord32());
    assertEquals(65536, strict("1a00010000").readWord32());
    assertEquals(-1, strict("1affffffff").readWord32()); // 2^32 - 1 bits as signed int
  }

  @Test
  void readWord32RejectsAboveRangeAndAliasing() {
    assertThrows(CborException.class, () -> strict("1b0000000100000000").readWord32()); // 2^32
    assertThrows(CborException.class, () -> strict("1bffffffffffffffff").readWord32()); // huge
  }

  @Test
  void readWord32RejectsWrongMajorType() {
    assertThrows(CborException.class, () -> strict("20").readWord32()); // negative int
  }

  // ─────────────────────────────── readUInt63 ────────────────────────────────

  @Test
  void readUInt63AcceptsUpToSignedMax() {
    assertEquals(0L, strict("00").readUInt63());
    assertEquals(1000L, strict("1903e8").readUInt63());
    assertEquals(Long.MAX_VALUE, strict("1b7fffffffffffffff").readUInt63()); // 2^63 - 1
  }

  @Test
  void readUInt63RejectsAtOrAboveTwoTo63() {
    assertThrows(CborException.class, () -> strict("1b8000000000000000").readUInt63()); // 2^63
    assertThrows(CborException.class, () -> strict("1bffffffffffffffff").readUInt63()); // 2^64 - 1
  }

  @Test
  void readUInt63RejectsWrongMajorType() {
    assertThrows(CborException.class, () -> strict("20").readUInt63()); // negative int (major 1)
  }

  // ─────────────────────────────── readNonZeroInt64 (mint) ────────────────────

  @Test
  void readNonZeroInt64AcceptsFullSignedRangeExceptZero() {
    assertEquals(1L, strict("01").readNonZeroInt64());
    assertEquals(-1L, strict("20").readNonZeroInt64());
    assertEquals(-10L, strict("29").readNonZeroInt64());
    assertEquals(Long.MAX_VALUE, strict("1b7fffffffffffffff").readNonZeroInt64()); // 2^63 - 1
    assertEquals(Long.MIN_VALUE, strict("3b7fffffffffffffff").readNonZeroInt64()); // -2^63
  }

  @Test
  void readNonZeroInt64RejectsZero() {
    assertThrows(CborException.class, () -> strict("00").readNonZeroInt64());
  }

  @Test
  void readNonZeroInt64RejectsOutsideSignedRange() {
    assertThrows(
        CborException.class, () -> strict("1b8000000000000000").readNonZeroInt64()); // 2^63
    assertThrows(
        CborException.class, () -> strict("3b8000000000000000").readNonZeroInt64()); // -2^63-1
  }

  @Test
  void readNonZeroInt64RejectsWrongMajorType() {
    assertThrows(CborException.class, () -> strict("40").readNonZeroInt64()); // byte string
  }

  // ─────────────────────────────── readPositiveCoin ──────────────────────────

  @Test
  void readPositiveCoinAcceptsOneToUnsignedMax() {
    assertEquals(1L, strict("01").readPositiveCoin());
    assertEquals(1_000_000L, strict("1a000f4240").readPositiveCoin());
    assertEquals(-1L, strict("1bffffffffffffffff").readPositiveCoin()); // 2^64-1 as unsigned bits
  }

  @Test
  void readPositiveCoinRejectsZero() {
    assertThrows(CborException.class, () -> strict("00").readPositiveCoin());
  }

  @Test
  void readPositiveCoinRejectsWrongMajorType() {
    assertThrows(CborException.class, () -> strict("20").readPositiveCoin()); // negative int
  }

  @Test
  void readPositiveCoinBigAcceptsFullUnsignedRange() {
    assertEquals(BigInteger.ONE, strict("01").readPositiveCoinBig());
    assertEquals(
        new BigInteger("18446744073709551615"), strict("1bffffffffffffffff").readPositiveCoinBig());
  }

  @Test
  void readPositiveCoinBigRejectsZero() {
    assertThrows(CborException.class, () -> strict("00").readPositiveCoinBig());
  }

  // ─────────────────────────────── readSmallTag ──────────────────────────────

  @Test
  void readSmallTagAcceptsValuesUpToMax() {
    assertEquals(0, strict("00").readSmallTag(3));
    assertEquals(3, strict("03").readSmallTag(3));
    assertEquals(24, strict("1818").readSmallTag(30));
  }

  @Test
  void readSmallTagRejectsAboveMax() {
    assertThrows(CborException.class, () -> strict("04").readSmallTag(3));
  }

  @Test
  void readSmallTagRejectsAliasingLowBitsOfALargeUint() {
    // 2^32 + 1 — low bits alias to discriminant 1, but the full argument is out of domain.
    assertThrows(CborException.class, () -> strict("1b0000000100000001").readSmallTag(3));
  }

  @Test
  void readSmallTagRejectsWrongMajorType() {
    assertThrows(CborException.class, () -> strict("20").readSmallTag(3)); // negative int
  }

  // ─────────────────────────────── exact array arity ─────────────────────────

  @Test
  void readArrayHeaderExactAcceptsMatchingDefiniteArray() {
    StrictCborReader r = strict("83010203"); // [1,2,3]
    r.readArrayHeaderExact(3);
    assertEquals(1, r.readUInt16Exact());
  }

  @Test
  void readArrayHeaderExactRejectsWrongCount() {
    assertThrows(CborException.class, () -> strict("820102").readArrayHeaderExact(3)); // [1,2]
    assertThrows(CborException.class, () -> strict("8401020304").readArrayHeaderExact(3));
  }

  @Test
  void readArrayHeaderExactRejectsIndefiniteArray() {
    // 0x9f … 0xff — indefinite even though it carries 3 elements.
    assertThrows(CborException.class, () -> strict("9f010203ff").readArrayHeaderExact(3));
  }

  @Test
  void readDefiniteArrayHeaderRejectsIndefinite() {
    assertEquals(3L, strict("83010203").readDefiniteArrayHeader());
    assertThrows(CborException.class, () -> strict("9f010203ff").readDefiniteArrayHeader());
  }

  @Test
  void readDefiniteArrayHeaderRangeEnforcesBounds() {
    assertEquals(3L, strict("83010203").readDefiniteArrayHeader(3, 4)); // tx envelope 3..4
    assertEquals(4L, strict("8401020304").readDefiniteArrayHeader(3, 4));
    assertThrows(CborException.class, () -> strict("820102").readDefiniteArrayHeader(3, 4));
    assertThrows(CborException.class, () -> strict("850102030405").readDefiniteArrayHeader(3, 4));
    assertThrows(CborException.class, () -> strict("9f010203ff").readDefiniteArrayHeader(3, 4));
  }

  @Test
  void readNonEmptyArrayHeaderAcceptsNonEmptyDefiniteAndIndefinite() {
    assertEquals(1L, strict("8101").readNonEmptyArrayHeader()); // [1]
    assertEquals(-1L, strict("9f01ff").readNonEmptyArrayHeader()); // indefinite [1]
  }

  @Test
  void readNonEmptyArrayHeaderRejectsEmpty() {
    assertThrows(CborException.class, () -> strict("80").readNonEmptyArrayHeader()); // []
    assertThrows(CborException.class, () -> strict("9fff").readNonEmptyArrayHeader()); // indef []
  }

  @Test
  void readArrayRunsElementDecoderExactlyDeclaredTimes() {
    List<Long> seen = new ArrayList<>();
    StrictCborReader r = strict("83010203"); // [1,2,3]
    r.readArray(3, () -> seen.add((long) r.readUInt16Exact()));
    assertEquals(List.of(1L, 2L, 3L), seen);
    assertTrue(r.isFullyConsumed());
  }

  @Test
  void readArrayRejectsWrongCountBeforeDecoding() {
    assertThrows(CborException.class, () -> strict("820102").readArray(3, () -> {}));
  }

  // ─────────────────────────────── strict int-keyed maps ─────────────────────

  /** Encode {@code {0: 7, 1: 9}} as a definite keyed map. */
  private static byte[] twoFieldMap() {
    return hex("a2 00 07 01 09");
  }

  @Test
  void intKeyedMapDecodesRequiredFields() {
    long[] got = new long[2];
    strict(twoFieldMap())
        .intKeyedMap()
        .required(0, r -> got[0] = r.readUInt16Exact())
        .required(1, r -> got[1] = r.readUInt16Exact())
        .decode();
    assertEquals(7, got[0]);
    assertEquals(9, got[1]);
  }

  @Test
  void intKeyedMapRejectsDuplicateKeysByDefault() {
    byte[] dup = hex("a2 00 07 00 09"); // {0:7, 0:9}
    assertThrows(
        CborException.class,
        () -> strict(dup).intKeyedMap().field(0, r -> r.readUInt16Exact()).decode());
  }

  @Test
  void intKeyedMapAllowsDuplicateKeysWhenConfigured() {
    List<Long> seen = new ArrayList<>();
    byte[] dup = hex("a2 00 07 00 09"); // {0:7, 0:9}
    strict(dup)
        .intKeyedMap()
        .duplicateKeys(DuplicateKeyPolicy.ALLOW)
        .field(0, r -> seen.add((long) r.readUInt16Exact()))
        .decode();
    assertEquals(List.of(7L, 9L), seen);
  }

  @Test
  void intKeyedMapRejectsMissingRequiredField() {
    byte[] onlyKey0 = hex("a1 00 07"); // {0:7}, missing required 1
    assertThrows(
        CborException.class,
        () ->
            strict(onlyKey0)
                .intKeyedMap()
                .required(0, r -> r.readUInt16Exact())
                .required(1, r -> r.readUInt16Exact())
                .decode());
  }

  @Test
  void intKeyedMapOptionalFieldMayBeAbsent() {
    byte[] onlyKey0 = hex("a1 00 07"); // {0:7}
    long[] got = {-1};
    strict(onlyKey0)
        .intKeyedMap()
        .required(0, r -> got[0] = r.readUInt16Exact())
        .field(1, r -> r.readUInt16Exact())
        .decode();
    assertEquals(7, got[0]);
  }

  @Test
  void intKeyedMapRejectsUnknownKeyByDefault() {
    byte[] withUnknown = hex("a2 00 07 1863 09"); // {0:7, 99:9}
    assertThrows(
        CborException.class,
        () -> strict(withUnknown).intKeyedMap().field(0, r -> r.readUInt16Exact()).decode());
  }

  @Test
  void intKeyedMapSkipsUnknownKeyWhenConfigured() {
    // {0:7, 99:[1,2]} — the unknown key's whole value subtree must be skipped.
    byte[] withUnknown = hex("a2 00 07 1863 820102");
    long[] got = {-1};
    strict(withUnknown)
        .intKeyedMap()
        .unknownKeys(UnknownKeyPolicy.SKIP)
        .field(0, r -> got[0] = r.readUInt16Exact())
        .decode();
    assertEquals(7, got[0]);
  }

  @Test
  void intKeyedMapAcceptsIndefiniteMapByDefault() {
    byte[] indef = hex("bf 00 07 01 09 ff"); // indefinite {0:7,1:9}
    long[] got = new long[2];
    strict(indef)
        .intKeyedMap()
        .required(0, r -> got[0] = r.readUInt16Exact())
        .required(1, r -> got[1] = r.readUInt16Exact())
        .decode();
    assertEquals(7, got[0]);
    assertEquals(9, got[1]);
  }

  @Test
  void intKeyedMapRejectsIndefiniteWhenDefiniteRequired() {
    byte[] indef = hex("bf 00 07 ff");
    assertThrows(
        CborException.class,
        () ->
            strict(indef)
                .intKeyedMap()
                .requireDefinite()
                .field(0, r -> r.readUInt16Exact())
                .decode());
  }

  @Test
  void intKeyedMapPerFieldNonEmptyValidatorRejectsEmptyCollection() {
    // {4: []} — key 4 (certificates) must be a non-empty array.
    byte[] emptyCerts = hex("a1 04 80");
    assertThrows(
        CborException.class,
        () ->
            strict(emptyCerts)
                .intKeyedMap()
                .field(4, StrictCborReader::readNonEmptyArrayHeader)
                .decode());
  }

  // ─────────────────────────────── strict byte-keyed maps ────────────────────

  @Test
  void byteKeyedMapVisitsEachKey() {
    // {h'aa': 1, h'bb': 2}
    byte[] m = hex("a2 41aa 01 41bb 02");
    List<String> keys = new ArrayList<>();
    strict(m)
        .forEachByteKey(
            DuplicateKeyPolicy.REJECT,
            (r, key) -> {
              keys.add(java.util.HexFormat.of().formatHex(key));
              r.readUInt16Exact();
            });
    assertEquals(List.of("aa", "bb"), keys);
  }

  @Test
  void byteKeyedMapRejectsDuplicateKeys() {
    byte[] m = hex("a2 41aa 01 41aa 02"); // {h'aa':1, h'aa':2}
    assertThrows(
        CborException.class,
        () -> strict(m).forEachByteKey(DuplicateKeyPolicy.REJECT, (r, key) -> r.readUInt16Exact()));
  }

  @Test
  void byteKeyedMapAllowsDuplicateKeysWhenConfigured() {
    byte[] m = hex("a2 41aa 01 41aa 02");
    int[] count = {0};
    strict(m)
        .forEachByteKey(
            DuplicateKeyPolicy.ALLOW,
            (r, key) -> {
              count[0]++;
              r.readUInt16Exact();
            });
    assertEquals(2, count[0]);
  }

  // ─────────────────────────────── complete consumption ──────────────────────

  @Test
  void requireFullyConsumedPassesWhenInputExhausted() {
    StrictCborReader r = strict("83010203");
    r.readArray(3, () -> r.readUInt16Exact());
    r.requireFullyConsumed(); // no throw
    assertTrue(r.isFullyConsumed());
  }

  @Test
  void requireFullyConsumedRejectsTrailingBytes() {
    // [1,2,3] followed by a stray 0x00 — the envelope arity (CBOR-05) must reject the trailer.
    StrictCborReader r = strict("83010203 00");
    r.readArray(3, () -> r.readUInt16Exact());
    assertFalse(r.isFullyConsumed());
    assertThrows(CborException.class, r::requireFullyConsumed);
  }

  // ─────────────────────────────── facade delegation ─────────────────────────

  @Test
  void facadeDelegatesLenientReadsToUnderlyingReader() {
    // The strict facade still exposes the raw value reads the ledger decoders need.
    StrictCborReader r = strict("42abcd"); // byte string h'abcd'
    assertArrayEquals(hex("abcd"), r.readByteStringBytes());
    assertTrue(r.isFullyConsumed());
  }
}
