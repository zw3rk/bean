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

import org.junit.jupiter.api.Test;

/** Wave 3 J5 textual-parser rows: AD174 (name grammar), AD175 (bare literals), CN192 (quoting). */
class UplcParserW3J5Test {

  private static UplcAst.Term term(String body) {
    return UplcParser.parse("(program 1.0.0 " + body + ")").term();
  }

  // ---- AD174: identifiers are (alpha|_)(alpha|digit|_|')* ---------------------------------

  /** (+) Underscore and apostrophe names parse. */
  @Test
  void ad174_validIdentifiersStillParse() {
    assertEquals(
        new UplcAst.Term.Lambda(
            UplcAst.Name.text("_x'1"), new UplcAst.Term.Variable(UplcAst.Name.text("_x'1"))),
        term("(lam _x'1 _x'1)"));
  }

  /** (-) A leading dash is not an identifier start, and a dash does not continue one. */
  @Test
  void ad174_dashIsNotAnIdentifierCharacter() {
    assertThrows(IllegalArgumentException.class, () -> term("(lam -x -x)"));
    assertThrows(IllegalArgumentException.class, () -> term("(lam x-y x-y)"));
  }

  // ---- AD175: only names / de Bruijn indices are variables --------------------------------

  /** (+) A name and a de Bruijn index are variables. */
  @Test
  void ad175_namesAndIndicesAreVariables() {
    assertEquals(new UplcAst.Term.Variable(UplcAst.Name.deBruijn(1)), term("1"));
    assertEquals(new UplcAst.Term.Variable(UplcAst.Name.text("x")), term("x"));
  }

  /** (-) A bare unit, bytestring or string literal is not a term. */
  @Test
  void ad175_bareLiteralsAreRefused() {
    assertThrows(IllegalArgumentException.class, () -> term("(lam x ())"));
    assertThrows(IllegalArgumentException.class, () -> term("(lam x #aabb)"));
    assertThrows(IllegalArgumentException.class, () -> term("(lam x \"s\")"));
  }

  // ---- CN192: quoted identifiers -----------------------------------------------------------

  /** (+) {@code (lam `a` `a`)} parses to the unquoted name. */
  @Test
  void cn192_quotedIdentifiersParse() {
    assertEquals(
        new UplcAst.Term.Lambda(
            UplcAst.Name.text("a"), new UplcAst.Term.Variable(UplcAst.Name.text("a"))),
        term("(lam `a` `a`)"));
    assertEquals(
        new UplcAst.Term.Variable(UplcAst.Name.text("x-1")), term("`x-1`")); // punctuation allowed
  }

  /** (-) An empty, unterminated or space-containing quoted identifier is refused. */
  @Test
  void cn192_malformedQuotedIdentifiersAreRefused() {
    assertThrows(IllegalArgumentException.class, () -> term("(lam `` x)"));
    assertThrows(IllegalArgumentException.class, () -> term("(lam `a x)"));
    assertThrows(IllegalArgumentException.class, () -> term("(lam `a b` x)"));
  }
}
