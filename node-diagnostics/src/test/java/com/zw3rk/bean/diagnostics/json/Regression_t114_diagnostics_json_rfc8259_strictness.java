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
package com.zw3rk.bean.diagnostics.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * T114 (S8-R7-C2): {@link DiagnosticsJson} must enforce the strict RFC 8259 grammar — no unescaped
 * control characters in strings, {@code backslash-u} escapes of exactly four ASCII hex digits, and
 * numbers without a leading {@code +}, leading zeros, or bare/trailing dots.
 */
final class Regression_t114_diagnostics_json_rfc8259_strictness {

  @Test
  void unescapedControlCharactersAreRejected() {
    assertThrows(IllegalArgumentException.class, () -> DiagnosticsJson.parse("\"a\u0001b\""));
    assertThrows(IllegalArgumentException.class, () -> DiagnosticsJson.parse("\"tab\there\""));
    // The escaped form stays valid.
    assertEquals("a\tb", DiagnosticsJson.parse("\"a\\tb\""));
  }

  @Test
  void nonAsciiHexUnicodeEscapesAreRejected() {
    assertThrows(IllegalArgumentException.class, () -> DiagnosticsJson.parse("\"\\u+041\""));
    assertThrows(IllegalArgumentException.class, () -> DiagnosticsJson.parse("\"\\u-001\""));
    assertThrows(IllegalArgumentException.class, () -> DiagnosticsJson.parse("\"\\u００４１\""));
    // Four ASCII hex digits stay valid.
    assertEquals("A", DiagnosticsJson.parse("\"\\u0041\""));
  }

  @Test
  void nonCanonicalNumbersAreRejected() {
    assertThrows(IllegalArgumentException.class, () -> DiagnosticsJson.parse("+5"));
    assertThrows(IllegalArgumentException.class, () -> DiagnosticsJson.parse("007"));
    assertThrows(IllegalArgumentException.class, () -> DiagnosticsJson.parse(".5"));
    assertThrows(IllegalArgumentException.class, () -> DiagnosticsJson.parse("5."));
  }

  @Test
  void canonicalNumbersStillParse() {
    assertEquals(0L, DiagnosticsJson.parse("0"));
    assertEquals(-12L, DiagnosticsJson.parse("-12"));
    assertEquals(0.5, ((Number) DiagnosticsJson.parse("0.5")).doubleValue());
    assertEquals(-2.5e3, ((Number) DiagnosticsJson.parse("-2.5e3")).doubleValue());
  }
}
