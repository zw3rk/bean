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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * PLT-7 — {@code BuiltinCbor.skipCborValue} narrowed 64-bit string lengths to {@code int} without a
 * bounds check and silently stopped at the end of truncated definite containers, so a caller
 * walking map keys ({@code decodeCborMap}) could read zero-padded keys or short arrays instead of
 * failing.
 *
 * <p>Oracle: the AR2-24 pattern already applied to {@code decodeCborMap} / {@code
 * decodeCborArrayElements} (see {@code Regression_ar2_24_data_map_and_list_truncation}): truncation
 * is a decode failure, never a short value. Well-formed inputs must skip exactly.
 */
final class Regression_sec_plt7_skip_cbor_value_bounds {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  private static int skipped(String h) {
    byte[] data = hex(h);
    int[] pos = {0};
    BuiltinCbor.skipCborValue(data, pos);
    return pos[0];
  }

  @Test
  void definiteStringClaimingMoreBytesThanPresentIsRejected() {
    // 0x44 = bytes(4), but only two content bytes follow.
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("44 0102"),
        "a definite string running past the buffer must fail, not point past the data");
  }

  @Test
  void hugeStringLengthIsRejected() {
    // 0x5b FFFFFFFFFFFFFFFF = bytes(2^64-1): negative as a signed long, and past any buffer.
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("5b FFFFFFFFFFFFFFFF"),
        "an unsatisfiable string length must fail, not narrow to int");
  }

  @Test
  void truncatedStringHeaderIsRejected() {
    // 0x5b needs eight length bytes; only one follows.
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("5b 01"),
        "a truncated length header must fail");
  }

  @Test
  void truncatedDefiniteArrayIsRejected() {
    // 0x83 = array(3), but only one element follows.
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("83 01"),
        "a definite array running out of bytes must fail, not yield a short array");
  }

  @Test
  void truncatedDefiniteMapIsRejected() {
    // 0xa1 = map(1) with a key but no value.
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("a1 01"),
        "a definite map running out of bytes must fail, not yield a short map");
  }

  @Test
  void unterminatedIndefiniteStringIsRejected() {
    // 0x5f = bytes(*), one chunk, no break.
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("5f 4100"),
        "an indefinite string without its break must fail");
  }

  @Test
  void unterminatedIndefiniteArrayIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("9f 01"),
        "an indefinite array without its break must fail");
  }

  @Test
  void unterminatedIndefiniteMapIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("bf 01 02"),
        "an indefinite map without its break must fail");
  }

  @Test
  void truncatedFloatTailIsRejected() {
    // 0xfb needs eight float bytes; only two follow.
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("fb 0102"),
        "a truncated float tail must fail, not point past the data");
  }

  @Test
  void reservedAdditionalInfoIsRejected() {
    // 0x1c/0x3d/0x5e = reserved additional info 28/29/30 on uint/nint/bytes.
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("1c"),
        "reserved additional info 28 must fail closed, not skip a zero-length head");
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("3d"),
        "reserved additional info 29 must fail closed, not skip a zero-length head");
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("5e"),
        "reserved additional info 30 must fail closed, not skip a zero-length head");
  }

  @Test
  void misplacedIndefiniteLengthIsRejected() {
    // 0x1f/0x3f/0xdf = indefinite-length marker on uint/nint/tag.
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("1f"),
        "indefinite length on major type 0 must fail closed");
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("3f"),
        "indefinite length on major type 1 must fail closed");
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("df"),
        "indefinite length on major type 6 must fail closed");
  }

  @Test
  void truncatedLengthHeadersAreRejected() {
    // 0x18/0x19/0x1a with fewer length bytes than the additional info demands.
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("18"),
        "a truncated 1-byte length header must fail");
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("1901"),
        "a truncated 2-byte length header must fail");
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("1a010203"),
        "a truncated 4-byte length header must fail");
  }

  @Test
  void wellFormedValuesSkipExactly() {
    assertEquals(4, skipped("83 010203"), "a complete array(3) skips its header plus elements");
    assertEquals(4, skipped("43010203"), "a complete bytes(3) skips its header plus bytes");
    assertEquals(4, skipped("5f 4100 ff"), "an indefinite string skips through its break");
    assertEquals(5, skipped("a2 01020304"), "a complete map(1) skips both pairs");
  }

  @Test
  void nonPlutusDataMajorTypesAreRejected() {
    // Major type 3 (text string) and major type 7 (simple/bool/null/float/break) are not
    // Plutus Data constructors and must be rejected by skipCborValue just like PlutusDataValidator.
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("6161"),
        "major type 3 (text string) must fail closed in skipCborValue");
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("f5"),
        "major type 7 (true) must fail closed in skipCborValue");
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("fb 3ff0000000000000"),
        "major type 7 (float) must fail closed in skipCborValue");
    assertThrows(
        IllegalArgumentException.class,
        () -> skipped("ff"),
        "major type 7 (stray break) must fail closed in skipCborValue");
  }
}
