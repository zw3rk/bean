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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Plutus V4 step E4 (J4): the textual parser reads the plutus 1.71.0.0 conformance corpus as
 * upstream's parser does.
 *
 * <p><b>The rules.</b>
 *
 * <ul>
 *   <li>{@code case} is a parse error before Plutus Core 1.1.0: plutus 1.71.0.0 ({@code 261766ad})
 *       {@code plutus-core/untyped-plutus-core/src/UntypedPlutusCore/Parser.hs:89-93} ({@code
 *       caseTerm}: {@code whenVersion (\v -> v < plcVersion110) $ fail "'case' is not allowed
 *       before version 1.1.0"}); the same at 1.68.0.0 ({@code 0768946c}, {@code :89-93}) and at
 *       {@code 252301cb} ({@code :85-89}), whose corpus case {@code term/case/case-07} also expects
 *       a parse error. bean's parser had the {@code constr} half of the rule only.
 *   <li>A {@code value} literal must be canonical in plutus 1.68 and 1.71: {@code
 *       plutus-core/plutus-core/src/PlutusCore/Parser/Builtin.hs:172-179} ({@code conValue =
 *       parseNestedList >>= Value.buildValueWith "Invalid literal value" pure pure}, identical at
 *       both releases) and {@code plutus-core/plutus-core/src/PlutusCore/Value.hs:692-757} at 1.71
 *       ({@code buildValueWith}: currency symbols strictly ascending, token names strictly
 *       ascending, no empty inner map, no zero quantity). plutus {@code 252301cb} and 1.63.0.0
 *       canonicalise instead ({@code Builtin.hs:93-100}, {@code Value.fromList}), which the
 *       vendored {@code 252301cb} corpus pins (its {@code builtin/constant/value/} cases {@code
 *       duplicate-keys}, {@code empty-tokens}, {@code unordered}, {@code zero-asset}); {@link
 *       UplcParser#parse(String)} keeps that reading, {@link UplcParser#parse(String, PlutusRules)}
 *       follows the release.
 * </ul>
 *
 * <p>The ledger hands plutus scripts as flat bytes, never as text (cardano-ledger {@code
 * a8202cd7f3} {@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:565-577}, the
 * relays' cardano-ledger-conway-1.22.1.0 tree {@code :520-532}): the textual parser is on no
 * consensus path, and no verdict changes.
 */
final class UplcParserReleaseTest {

  /** Every entry: the corpus parser of {@code 252301cb}, and the parsers of 1.68 and 1.71. */
  private static final Map<String, Function<String, UplcAst.Program>> EVERY_ENTRY =
      Map.of(
          "parse(text)", UplcParser::parse,
          "parse(text, LEGACY_1_68)", t -> UplcParser.parse(t, PlutusRules.LEGACY_1_68),
          "parse(text, DIJKSTRA_1_71)", t -> UplcParser.parse(t, PlutusRules.DIJKSTRA_1_71));

  /** The release entries, which refuse a non-canonical value literal. */
  private static final Map<String, Function<String, UplcAst.Program>> RELEASE_ENTRIES =
      Map.of(
          "parse(text, LEGACY_1_68)", t -> UplcParser.parse(t, PlutusRules.LEGACY_1_68),
          "parse(text, DIJKSTRA_1_71)", t -> UplcParser.parse(t, PlutusRules.DIJKSTRA_1_71));

  /**
   * Non-canonical value literals, each with the value {@code 252301cb}'s parser canonicalises it to
   * (written as canonical literal text).
   */
  private static final Map<String, String> NON_CANONICAL =
      Map.of(
          // currency symbols out of order (as bytes #123456 precedes #88)
          "[(#88, [(#aa, 1)]), (#123456, [(#bb, 2)])]",
              "[(#123456, [(#bb, 2)]), (#88, [(#aa, 1)])]",
          // a currency symbol twice
          "[(#00, [(#aa, 1)]), (#00, [(#bb, 2)])]", "[(#00, [(#aa, 1), (#bb, 2)])]",
          // token names out of order (#ff is above #0000 as bytes)
          "[(#, [(#ff, 1), (#0000, 2)])]", "[(#, [(#0000, 2), (#ff, 1)])]",
          // a token name twice
          "[(#, [(#aa, 3), (#aa, 4)])]", "[(#, [(#aa, 7)])]",
          // an empty token list
          "[(#, []), (#aa, [(#bb, 1)])]", "[(#aa, [(#bb, 1)])]",
          // a zero quantity
          "[(#, [(#, 0), (#aa, 1)])]", "[(#, [(#aa, 1)])]");

  /** Canonical value literals: every entry reads them alike. */
  private static final List<String> CANONICAL =
      List.of(
          "[]",
          "[(#, [(#, 123), (#bb, 50000)]), (#ffff, [(#aa, -10), (#bb, 20)])]",
          // byte order: the empty key, then a key and its extensions, then larger first bytes
          "[(#, [(#11, 11), (#4567, 4567), (#ff, -4)]),"
              + " (#00, [(#, 5), (#00, 1), (#0000, -8), (#0000000000000000, 44)])]",
          "[(#aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa,"
              + " [(#, 170141183460469231731687303715884105727),"
              + " (#00, -170141183460469231731687303715884105728)])]");

  /** (−) plutus 1.68 and 1.71 refuse each non-canonical value literal. */
  @Test
  void aNonCanonicalValueLiteralIsAParseErrorUnderPlutus168And171() {
    for (String literal : NON_CANONICAL.keySet()) {
      for (var entry : RELEASE_ENTRIES.entrySet()) {
        assertThrows(
            IllegalArgumentException.class,
            () -> entry.getValue().apply(program(literal)),
            entry.getKey() + " accepted " + literal);
      }
    }
  }

  /**
   * (+) The neighbour: the corpus parser ({@code 252301cb}) still canonicalises each of them, so
   * the vendored 999-case corpus reads as before.
   */
  @Test
  void theCorpusParserStillCanonicalises() {
    for (var e : NON_CANONICAL.entrySet()) {
      assertEquals(
          valueOf(UplcParser.parse(program(e.getValue()), PlutusRules.DIJKSTRA_1_71)),
          valueOf(UplcParser.parse(program(e.getKey()))),
          e.getKey());
    }
  }

  /** (+) A canonical value literal parses to the same value under every entry. */
  @Test
  void aCanonicalValueLiteralParsesAlikeUnderEveryEntry() {
    for (String literal : CANONICAL) {
      SortedMap<String, SortedMap<String, BigInteger>> expected =
          valueOf(UplcParser.parse(program(literal)));
      for (var entry : EVERY_ENTRY.entrySet()) {
        assertEquals(
            expected, valueOf(entry.getValue().apply(program(literal))), entry.getKey() + literal);
      }
    }
    // the byte order of the third literal, as parsed
    assertEquals(
        List.of("", "00"),
        List.copyOf(
            valueOf(UplcParser.parse(program(CANONICAL.get(2)), PlutusRules.LEGACY_1_68))
                .keySet()));
    assertEquals(
        List.of("", "00", "0000", "0000000000000000"),
        List.copyOf(
            new TreeMap<>(
                    valueOf(UplcParser.parse(program(CANONICAL.get(2)), PlutusRules.DIJKSTRA_1_71))
                        .get("00"))
                .keySet()));
  }

  /** (−) {@code case} in a Plutus Core 1.0.0 program is a parse error under every entry. */
  @Test
  void caseBeforePlutusCore110IsAParseError() {
    for (String source :
        List.of(
            "(program 1.0.0 (case (con integer 1)))",
            "(program 1.0.0 (case (con integer 0) (con integer 7)))",
            "(program 1.0.0 (lam x (case x (lam y y))))")) {
      for (var entry : EVERY_ENTRY.entrySet()) {
        assertThrows(
            IllegalArgumentException.class,
            () -> entry.getValue().apply(source),
            entry.getKey() + " accepted " + source);
      }
    }
  }

  /** (+) The neighbour: {@code case} from Plutus Core 1.1.0 parses as before. */
  @Test
  void caseFromPlutusCore110Parses() {
    for (String source :
        List.of(
            "(program 1.1.0 (case (con integer 0) (con integer 7)))",
            "(program 1.1.0 (case (constr 1 (con integer 5)) (con integer 0) (lam x x)))",
            "(program 1.2.0 (case (con data (Constr 0 [])) (lam fields fields)))")) {
      for (var entry : EVERY_ENTRY.entrySet()) {
        UplcAst.Program program = entry.getValue().apply(source);
        assertInstanceOf(UplcAst.Term.Case.class, program.term(), entry.getKey() + source);
      }
    }
  }

  private static String program(String valueLiteral) {
    return "(program 1.0.0 (con value " + valueLiteral + "))";
  }

  private static SortedMap<String, SortedMap<String, BigInteger>> valueOf(UplcAst.Program p) {
    UplcAst.Term.Constant constant = assertInstanceOf(UplcAst.Term.Constant.class, p.term());
    return assertInstanceOf(UplcAst.Const.ValueValue.class, constant.value()).assets();
  }
}
