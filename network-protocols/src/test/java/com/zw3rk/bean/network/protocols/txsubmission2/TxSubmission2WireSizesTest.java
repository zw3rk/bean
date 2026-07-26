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
package com.zw3rk.bean.network.protocols.txsubmission2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Pins the neutral TxSubmission2 transaction-size arithmetic used by protocol providers. */
final class TxSubmission2WireSizesTest {

  @Test
  void matchesCanonicalCborInCborBoundariesAndTheCodecCompatibilityMethod() {
    long[][] cases = {
      {0L, 3L},
      {23L, 26L},
      {24L, 28L},
      {255L, 259L},
      {256L, 261L},
      {65_535L, 65_540L},
      {65_536L, 65_543L},
      {Long.MAX_VALUE - 7L, Long.MAX_VALUE}
    };

    for (long[] testCase : cases) {
      long innerLength = testCase[0];
      long expected = testCase[1];
      assertEquals(expected, TxSubmission2WireSizes.txWireSize(innerLength));
      assertEquals(
          TxSubmission2.txWireSize(innerLength),
          TxSubmission2WireSizes.txWireSize(innerLength),
          "neutral helper stays byte-for-byte compatible with the codec API");
    }
  }

  @Test
  void rejectsNegativeLengths() {
    assertThrows(IllegalArgumentException.class, () -> TxSubmission2WireSizes.txWireSize(-1L));
    assertThrows(
        IllegalArgumentException.class, () -> TxSubmission2WireSizes.txWireSize(Long.MIN_VALUE));
  }

  @Test
  void rejectsAnUnrepresentableWireSizeInsteadOfOverflowing() {
    assertThrows(
        ArithmeticException.class, () -> TxSubmission2WireSizes.txWireSize(Long.MAX_VALUE - 6L));
    assertThrows(
        ArithmeticException.class, () -> TxSubmission2WireSizes.txWireSize(Long.MAX_VALUE));
  }
}
