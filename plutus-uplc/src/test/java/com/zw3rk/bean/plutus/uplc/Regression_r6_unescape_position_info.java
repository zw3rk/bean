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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * T87 (S2-R6-C2) — the numeric string-escape arms throw positioned errors: an out-of-range decimal,
 * hex, or octal escape fails with the {@code "at line L, column C (pos P)"} prefix the parser
 * contract promises, instead of a bare {@code NumberFormatException} / {@code
 * IllegalArgumentException} from tokenization.
 */
final class Regression_r6_unescape_position_info {

  @Test
  void anOutOfRangeDecimalEscapeCarriesPositionInfo() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcParser.parse("(program 1.0.0 (con string \"\\4294967296\"))"));
    assertPositioned(e, "decimal");
  }

  @Test
  void anOutOfRangeHexEscapeCarriesPositionInfo() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcParser.parse("(program 1.0.0 (con string \"\\x110000\"))"));
    assertPositioned(e, "hex");
  }

  @Test
  void anOutOfRangeOctalEscapeCarriesPositionInfo() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> UplcParser.parse("(program 1.0.0 (con string \"\\o77777777777\"))"));
    assertPositioned(e, "octal");
  }

  @Test
  void validEscapesStillParse() {
    assertDoesNotThrow(
        () -> UplcParser.parse("(program 1.0.0 (con string \"\\65\\x41\\o101\"))"),
        "decimal, hex and octal escapes for 'A' stay accepted");
  }

  /**
   * T96 (S2-R7-C1) — only ASCII hex digits belong in a {@code \x} escape: fullwidth Unicode decimal
   * digits (U+FF11 U+FF12, which {@code Character.digit(..., 16)} scores as {@code 12}) must stay
   * literal text instead of decoding to U+0012.
   */
  @Test
  void fullwidthDigitsAreNotHexDigits() {
    UplcAst.Program parsed = UplcParser.parse("(program 1.0.0 (con string \"\\x\uFF11\uFF12\"))");
    UplcAst.Const.StringValue text =
        assertInstanceOf(
            UplcAst.Const.StringValue.class,
            ((UplcAst.Term.Constant) parsed.term()).value(),
            "a string constant");
    assertEquals(
        "x\uFF11\uFF12", text.value(), "the escape letter and the fullwidth digits stay literal");
  }

  private static void assertPositioned(IllegalArgumentException e, String what) {
    assertTrue(
        e.getMessage().contains("at line 1, column"),
        "the " + what + " escape error carries line/column info, was: " + e.getMessage());
    assertTrue(
        e.getMessage().contains("Invalid escape sequence"),
        "the " + what + " escape error names its cause, was: " + e.getMessage());
  }
}
