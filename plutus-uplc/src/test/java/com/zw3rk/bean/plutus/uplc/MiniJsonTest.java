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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** T151 — MiniJson rejects non-ASCII-hex unicode escapes and positions number errors. */
final class MiniJsonTest {

  private static IllegalArgumentException parseFails(String doc) {
    return assertThrows(IllegalArgumentException.class, () -> MiniJson.parse(doc));
  }

  private static void assertPositioned(IllegalArgumentException e) {
    assertTrue(
        e.getMessage().contains("offset"), "rejection carries position context: " + e.getMessage());
  }

  @Test
  void asciiHexEscapesStillParse() {
    assertEquals("A", MiniJson.parse("\"\\u0041\""));
    assertEquals("J", MiniJson.parse("\"\\u004A\""));
    assertEquals("j", MiniJson.parse("\"\\u006a\""));
  }

  @Test
  void signedUnicodeEscapeIsRejected() {
    IllegalArgumentException e = parseFails("\"\\u+061\"");
    assertPositioned(e);
    assertTrue(e.getMessage().contains("unicode escape"), e.getMessage());
  }

  @Test
  void fullwidthHexDigitsAreRejected() {
    // U+FF11 FULLWIDTH DIGIT ONE is a Unicode Nd digit that Integer.parseInt(radix 16) accepts.
    IllegalArgumentException e = parseFails("\"\\uFF\uff111\"");
    assertPositioned(e);
    assertTrue(e.getMessage().contains("unicode escape"), e.getMessage());
  }

  @Test
  void truncatedUnicodeEscapeIsRejected() {
    assertPositioned(parseFails("\"\\u12\""));
    assertPositioned(parseFails("\"\\u\""));
  }

  @Test
  void malformedNumbersArePositioned() {
    for (String doc : new String[] {"[1e]", "[-]", "[+]", "[99999999999999999999999]"}) {
      IllegalArgumentException e = parseFails(doc);
      assertPositioned(e);
      assertTrue(e.getMessage().contains("invalid number"), doc + ": " + e.getMessage());
    }
  }

  @Test
  void wellFormedNumbersStillParse() {
    assertEquals(42L, MiniJson.parse("42"));
    assertEquals(-7L, MiniJson.parse("-7"));
    assertEquals(List.of(3L), MiniJson.parse("[3.0]"));
    assertEquals(List.of(1L, 2L), MiniJson.parse("[1, 2]"));
  }
}
