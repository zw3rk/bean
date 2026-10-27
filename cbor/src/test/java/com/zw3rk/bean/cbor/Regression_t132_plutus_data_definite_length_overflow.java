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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T132: a definite-length count that cannot fit in the bytes left (up to 2^64-1, including a
 * wrapped {@code pairs * 2} map budget) must fail fast with a {@link CborException} instead of
 * walking to the end of input. Unsigned comparison throughout: a wrapped count still exceeds any
 * real remainder.
 */
@Timeout(30)
final class Regression_t132_plutus_data_definite_length_overflow {

  private static MemorySegment bytes(String hex) {
    return MemorySegment.ofArray(HexFormat.of().parseHex(hex));
  }

  @Test
  void giganticTopLevelCountsFailFast() {
    assertThrows(
        CborException.class, () -> PlutusDataGrammar.checkWhole(bytes("9b" + "ff".repeat(16))));
    assertThrows(
        CborException.class, () -> PlutusDataGrammar.checkWhole(bytes("bb" + "ff".repeat(16))));
  }

  @Test
  void giganticNestedCountsFailFast() {
    assertThrows(
        CborException.class,
        () -> PlutusDataGrammar.checkWhole(bytes("81" + "9b" + "ff".repeat(16))));
    assertThrows(
        CborException.class,
        () -> PlutusDataGrammar.checkWhole(bytes("d879" + "9b" + "ff".repeat(16))));
  }

  @Test
  void wellFormedDataStillPasses() {
    assertDoesNotThrow(() -> PlutusDataGrammar.checkWhole(bytes("820000")));
    assertDoesNotThrow(() -> PlutusDataGrammar.checkWhole(bytes("d879820000")));
  }
}
