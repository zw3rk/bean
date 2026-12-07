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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** {@link CborDiagnostic} text-string rendering — control/quote/backslash escaping (LOWLVL-16). */
final class CborDiagnosticTest {

  /** A plain text string renders as-is inside the wrapping quotes. */
  @Test
  void plainTextStringIsUnchanged() {
    // CBOR text string "abc": 0x63 (major 3, len 3) then the UTF-8 bytes.
    byte[] cbor = {0x63, 0x61, 0x62, 0x63};
    assertEquals("\"abc\"", CborDiagnostic.toDiagnostic(cbor));
  }

  /**
   * A text string carrying {@code "}, {@code \} and a control char must render escaped, never raw —
   * otherwise an on-chain string could forge structure in a diagnostic/error log (log spoofing).
   */
  @Test
  void quoteBackslashAndControlCharsAreEscaped() {
    // CBOR text string of the 5 bytes: 'a' '"' 'b' '\' '\n'  → header 0x65 (major 3, len 5).
    byte[] cbor = {0x65, 0x61, 0x22, 0x62, 0x5C, 0x0A};

    String out = CborDiagnostic.toDiagnostic(cbor);

    String q = "\""; // a single double-quote character
    String expected =
        q // opening wrapper quote
            + "a"
            + "\\\"" // escaped '"'  -> backslash + quote
            + "b"
            + "\\\\" // escaped '\'  -> two backslashes
            + "\\u000a" // escaped newline (0x0A) -> backslash + u000a
            + q; // closing wrapper quote
    assertEquals(expected, out);

    // No raw structure-forging bytes survive into the rendered text.
    assertFalse(out.indexOf('\n') >= 0, "a raw newline must not reach the diagnostic output");
    assertTrue(out.contains("\\\""), "the embedded quote must render escaped as \\\"");
    assertTrue(out.contains("\\u000a"), "the control char must render as a \\u escape");
  }

  /** AD166: a tag at or above 2^63 renders unsigned (RFC 8949), not as a negative decimal. */
  @Test
  void ad166_hugeTagRendersUnsigned() {
    byte[] cbor = {(byte) 0xDB, -1, -1, -1, -1, -1, -1, -1, -1, 0x00};
    assertEquals("18446744073709551615(0)", CborDiagnostic.toDiagnostic(cbor)); // (-) the defect
    byte[] small = {(byte) 0xC1, 0x00}; // (+) tag 1
    assertEquals("1(0)", CborDiagnostic.toDiagnostic(small));
  }
}
