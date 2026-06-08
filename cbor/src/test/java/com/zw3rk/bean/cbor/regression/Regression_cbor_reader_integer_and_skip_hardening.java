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
package com.zw3rk.bean.cbor.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression for codebase-review finding H-8 — CborReader integer/skip hardening:
 *
 * <ul>
 *   <li><b>readInt overflow:</b> an unsigned argument ≥ 2^63 was returned as a negative {@code
 *       long} (major 0), and major-1 {@code -1 - arg} overflowed — both silent.
 *   <li><b>skipValue major-7:</b> reserved additional-info 28–30 and the break marker (31) were
 *       silently accepted as a zero-byte simple value, so a malformed item was skipped without
 *       error (a stream-desync hazard).
 *   <li><b>advance overflow:</b> {@code pos + n} could wrap for a hostile near-{@code Long.MAX}
 *       declared length, bypassing the bounds check (throwing IndexOutOfBounds, not CborException).
 * </ul>
 */
final class Regression_cbor_reader_integer_and_skip_hardening {

  private static CborReader reader(String hex) {
    return new CborReader(MemorySegment.ofArray(HexFormat.of().parseHex(hex)));
  }

  @Test
  void readIntRejectsUnsignedValueTooLargeForSignedLong() {
    // 0x1b + 0x8000000000000000 = uint 2^63 — does not fit a signed long.
    assertThrows(CborException.class, () -> reader("1b8000000000000000").readInt());
    // uint 2^64-1 likewise.
    assertThrows(CborException.class, () -> reader("1bffffffffffffffff").readInt());
  }

  @Test
  void readIntRejectsNegativeOutOfRangeButKeepsTheMinimum() {
    // major 1, arg 2^63 → -1 - 2^63 overflows.
    assertThrows(CborException.class, () -> reader("3b8000000000000000").readInt());
    // major 1, arg 2^63-1 → -2^63 = Long.MIN_VALUE, the valid minimum (must NOT throw).
    assertEquals(Long.MIN_VALUE, reader("3b7fffffffffffffff").readInt());
  }

  @Test
  void skipValueRejectsReservedMajor7() {
    for (String hex : new String[] {"fc", "fd", "fe"}) { // additional-info 28/29/30 are reserved
      assertThrows(CborException.class, () -> reader(hex).skipValue(), "reserved 0x" + hex);
    }
  }

  @Test
  void skipValueRejectsBareBreak() {
    // 0xFF break outside an indefinite-length container is malformed, not a skippable value.
    assertThrows(CborException.class, () -> reader("ff").skipValue());
  }

  @Test
  void readByteStringRejectsHostileLength() {
    // bstr header claiming 2^63-1 bytes over a tiny buffer must throw a CborException cleanly,
    // not overflow `pos + n` into a negative offset (which surfaces as IndexOutOfBounds).
    assertThrows(CborException.class, () -> reader("5b7fffffffffffffff").readByteString());
  }
}
