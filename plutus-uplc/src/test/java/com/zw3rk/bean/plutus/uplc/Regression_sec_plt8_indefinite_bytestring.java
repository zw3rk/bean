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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * PLT-8 — {@code BuiltinCbor.decodeCborByteString}'s indefinite form returned the partial bytes
 * when the input ended before the {@code 0xFF} break, and recursed into nested indefinite chunks
 * with no depth guard, so malformed (RFC 8949-invalid) inputs decoded instead of failing and
 * unbounded nesting recursed without bound.
 *
 * <p>Oracle: the AR2-24 pattern already applied to {@code decodeCborMap} (see {@code
 * Regression_ar2_24_data_map_and_list_truncation}): the indefinite form terminates only on a break,
 * and chunks are definite-length. Well-formed inputs must decode exactly.
 */
final class Regression_sec_plt8_indefinite_bytestring {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  @Test
  void indefiniteStringWithoutBreakIsRejected() {
    // 0x5f = bytes(*), one definite chunk, no break: previously returned the partial [0x00].
    assertThrows(
        IllegalArgumentException.class,
        () -> BuiltinCbor.decodeCborByteString(hex("5f 4100")),
        "an indefinite byte string must reach its break");
  }

  @Test
  void emptyIndefiniteStringWithoutBreakIsRejected() {
    // 0x5f alone: previously returned an empty array.
    assertThrows(
        IllegalArgumentException.class,
        () -> BuiltinCbor.decodeCborByteString(hex("5f")),
        "a bare indefinite header must reach its break");
  }

  @Test
  void nestedIndefiniteChunkIsRejected() {
    // 0x5f 0x5f ...: a nested indefinite header is not a definite chunk (RFC 8949).
    assertThrows(
        IllegalArgumentException.class,
        () -> BuiltinCbor.decodeCborByteString(hex("5f 5f 4100 ff ff")),
        "a nested indefinite-length chunk must be refused, not recursed into");
  }

  @Test
  void truncatedChunkIsRejected() {
    // 0x5f 0x42 0x00: the chunk claims two bytes but carries one, and no break follows.
    assertThrows(
        IllegalArgumentException.class,
        () -> BuiltinCbor.decodeCborByteString(hex("5f 4200")),
        "a truncated chunk must fail");
  }

  @Test
  void wellFormedStringsStillDecode() {
    assertArrayEquals(
        new byte[] {0x00, 0x01},
        BuiltinCbor.decodeCborByteString(hex("5f 4100 4101 ff")),
        "two chunks plus break decode to the concatenation");
    assertArrayEquals(
        new byte[0],
        BuiltinCbor.decodeCborByteString(hex("5f ff")),
        "an immediately-terminated indefinite string is empty");
    assertArrayEquals(
        new byte[] {0x01, 0x02, 0x03},
        BuiltinCbor.decodeCborByteString(hex("43010203")),
        "a definite string still decodes");
    // Multi-byte definite chunk widths inside the indefinite form stay legal.
    assertArrayEquals(
        new byte[] {0x00, 0x01},
        BuiltinCbor.decodeCborByteString(hex("5f 5802 0001 ff")),
        "a two-byte definite chunk still decodes");
  }
}
