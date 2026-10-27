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
package com.zw3rk.bean.testkit.ledgerrules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * T159: backslash-u escapes accept ASCII hex only.
 *
 * <p>Note: the JSON texts under test are built by concatenation so that no raw backslash-u sequence
 * appears in this source; Java processes those escapes before parsing, even in comments.
 */
final class Batch2Lane2JsonUnicodeTest {

  private static String escaped(String hex) {
    return "\"" + "\\" + "u" + hex + "\"";
  }

  @Test
  void validAsciiHexEscapeDecodes() {
    assertEquals("a", Json.parse(escaped("0061")));
    assertEquals("A", Json.parse(escaped("0041")));
  }

  @Test
  void plusSignEscapeRejected() {
    assertThrows(IllegalArgumentException.class, () -> Json.parse(escaped("+061")));
  }

  @Test
  void minusSignEscapeRejected() {
    assertThrows(IllegalArgumentException.class, () -> Json.parse(escaped("-061")));
  }

  @Test
  void fullwidthUnicodeDigitsRejected() {
    // U+FF11 FULLWIDTH DIGIT ONE .. U+FF14: accepted by Integer.parseInt(..., 16), rejected here.
    String fullwidth = "\"" + "\\" + "u" + "１２３４" + "\"";
    assertThrows(IllegalArgumentException.class, () -> Json.parse(fullwidth));
  }
}
