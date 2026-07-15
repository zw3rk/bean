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
package com.zw3rk.bean.wallet.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * Regression (WALLET-6 / F2): the Send panel converted an ADA amount to lovelace via {@code
 * (long)(Double.parseDouble(text) * 1_000_000)}. Because {@code 4.10} has no exact {@code double}
 * representation, the product is {@code 4_099_999.999…} and the {@code (long)} cast truncated it to
 * {@code 4_099_999} — silently short-changing the user by a lovelace on ordinary inputs.
 *
 * <p>The fix parses through {@link java.math.BigDecimal} ({@code
 * movePointRight(6).longValueExact}), which is exact for any decimal input and rejects a
 * sub-lovelace amount cleanly instead of truncating.
 */
final class Regression_ada_to_lovelace_bigdecimal {

  @Test
  void fourPointOneAdaIsExactlyFourPointOneMillionLovelace() {
    // The headline case the old double path got wrong (yielded 4_099_999).
    assertEquals(4_100_000L, SendPanel.adaToLovelace("4.10"));
  }

  @Test
  void variousDecimalsAreExact() {
    assertEquals(1_000_000L, SendPanel.adaToLovelace("1"));
    assertEquals(1_000_000L, SendPanel.adaToLovelace("1.000000"));
    assertEquals(1_234_567L, SendPanel.adaToLovelace("1.234567"));
    assertEquals(0L, SendPanel.adaToLovelace("0"));
    assertEquals(10_000_000_000L, SendPanel.adaToLovelace("10000"));
    // Surrounding whitespace is trimmed, matching the old behaviour.
    assertEquals(4_100_000L, SendPanel.adaToLovelace("  4.10 "));
  }

  @Test
  void fractionalLovelaceIsRejectedNotTruncated() {
    // 7 fractional digits = finer than one lovelace: reject rather than silently drop the digit.
    assertThrows(NumberFormatException.class, () -> SendPanel.adaToLovelace("1.2345678"));
  }

  @Test
  void nonNumericTextIsRejected() {
    assertThrows(NumberFormatException.class, () -> SendPanel.adaToLovelace("abc"));
    assertThrows(NumberFormatException.class, () -> SendPanel.adaToLovelace(""));
  }
}
