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
package com.zw3rk.bean.plutus.uplc.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Regression X19 (multi-scalar multiplication): {@code bls12_381_G1_multiScalarMul} and {@code
 * bls12_381_G2_multiScalarMul} check the types of both lists before their elements.
 *
 * <p>The rule, in IntersectMBO/plutus at 1.67.0.0 (cardano-ledger a8202cd7f3 builds against {@code
 * plutus-ledger-api >=1.67}, {@code libs/cardano-ledger-core/cardano-ledger-core.cabal:143}, and
 * fails a script on any evaluation error, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Evaluate.hs:378-380}):
 *
 * <ul>
 *   <li>{@code Bls12_381_G1_multiScalarMul :: [Integer] -> [BLS12_381.G1.Element] -> BuiltinResult
 *       BLS12_381.G1.Element}, and the same over G2, {@code
 *       plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:2405-2420};
 *   <li>each list is unlifted by {@code readKnownConstant}, {@code
 *       plutus-core/plutus-core/src/PlutusCore/Builtin/KnownType.hs:310-323} (the default {@code
 *       readKnown}, {@code :423-426}; the list instance, {@code
 *       plutus-core/plutus-core/src/PlutusCore/Default/Universe.hs:428-430}): it compares the
 *       expected type tag with the constant's whole type tag and fails with "Type mismatch" when
 *       they differ, before any element is looked at.
 * </ul>
 *
 * The same code is at plutus 1.63.0.0, which cardano-node 11.0.1 (the operator's relays,
 * cardano-ledger-conway 1.22.1.0, {@code plutus-ledger-api >=1.56}) builds against: {@code
 * Builtins.hs:2402-2417}, {@code KnownType.hs:310-323} and {@code :423-426}, {@code
 * Universe.hs:428-430}; the ledger verdict is {@code Evaluate.hs:390-392} there.
 *
 * <p>The defect. bean looked only at the elements it multiplies, the first {@code min} of the two
 * lengths, so an empty list of another type passed, and so did a list of another type of any length
 * when the other list was empty: the result was the point at infinity. The reference fails such a
 * script and bean evaluated it: a phase-2 verdict that differs from the network's. Both builtins
 * are in batch 6: every Plutus language from protocol version 11 ({@code
 * plutus-ledger-api/src/PlutusLedgerApi/Common/Versions.hs:317-340}).
 *
 * <p>Every (−) program is one the reference evaluator fails; every (+) program is its valid
 * neighbour, which must keep evaluating to the point it names. Each runs from the textual syntax
 * and from flat bytes decoded the way the ledger decodes a script of each Plutus language at
 * protocol version 11.
 */
final class Regression_x19_multiscalarmul_checks_the_types_of_its_lists {

  private static final ExBudget BUDGET = new ExBudget(10_000_000_000L, 14_000_000L);

  /** A program the reference evaluator fails, or a valid neighbour. */
  private record Program(String name, String source) {
    @Override
    public String toString() {
      return name;
    }
  }

  /** The group a program multiplies in: its builtin names and its point at infinity. */
  private enum Group {
    G1("bls12_381_G1", "bls12_381_G1_element", 48),
    G2("bls12_381_G2", "bls12_381_G2_element", 96);

    final String prefix;
    final String elementType;
    final int compressedBytes;

    Group(String prefix, String elementType, int compressedBytes) {
      this.prefix = prefix;
      this.elementType = elementType;
      this.compressedBytes = compressedBytes;
    }

    /** The point at infinity, uncompressed from its compressed form (c0 00 … 00). */
    String infinity() {
      return "[ (builtin "
          + prefix
          + "_uncompress) (con bytestring #c0"
          + "00".repeat(compressedBytes - 1)
          + ") ]";
    }

    /** The empty list constant of this group's elements. */
    String emptyPoints() {
      return "(con (list " + elementType + ") [])";
    }

    /** The other group's element type. */
    String otherElementType() {
      return this == G1 ? G2.elementType : G1.elementType;
    }

    String msm(String scalars, String points) {
      return "[ [ (builtin " + prefix + "_multiScalarMul) " + scalars + " ] " + points + " ]";
    }

    String equal(String a, String b) {
      return "[ [ (builtin " + prefix + "_equal) " + a + " ] " + b + " ]";
    }
  }

  private static Program fails(Group g, String name, String scalars, String points) {
    return new Program(g + ": " + name, "(program 1.0.0 " + g.msm(scalars, points) + ")");
  }

  /** A program that is true exactly when the multiplication gives the point {@code expected}. */
  private static Program accepts(
      Group g, String name, String scalars, String points, String expected) {
    return new Program(
        g + ": " + name, "(program 1.0.0 " + g.equal(g.msm(scalars, points), expected) + ")");
  }

  static Stream<Program> programsTheReferenceFails() {
    return Arrays.stream(Group.values())
        .flatMap(
            g ->
                Stream.of(
                    fails(
                        g,
                        "the empty list of data as scalars",
                        "(con (list data) [])",
                        g.emptyPoints()),
                    fails(
                        g,
                        "mkNilData as scalars",
                        "[ (builtin mkNilData) (con unit ()) ]",
                        g.emptyPoints()),
                    fails(
                        g,
                        "the empty list of the other group's elements as points",
                        "(con (list integer) [])",
                        "(con (list " + g.otherElementType() + ") [])"),
                    fails(
                        g,
                        "the empty list of bytestrings as points",
                        "(con (list integer) [1])",
                        "(con (list bytestring) [])"),
                    fails(
                        g,
                        "a list of data as points, with no scalar",
                        "(con (list integer) [])",
                        "(con (list data) [I 1])"),
                    fails(
                        g,
                        "a list of bytestrings as scalars, with no point",
                        "(con (list bytestring) [#00])",
                        g.emptyPoints())));
  }

  static Stream<Program> programsTheReferenceAccepts() {
    return Arrays.stream(Group.values())
        .flatMap(
            g -> {
              String onePoint =
                  "[ [ (force (builtin mkCons)) " + g.infinity() + " ] " + g.emptyPoints() + " ]";
              return Stream.of(
                  accepts(
                      g,
                      "no scalar and no point",
                      "(con (list integer) [])",
                      g.emptyPoints(),
                      g.infinity()),
                  accepts(
                      g,
                      "two scalars and no point",
                      "(con (list integer) [1, 2])",
                      g.emptyPoints(),
                      g.infinity()),
                  accepts(
                      g,
                      "one scalar and one point",
                      "(con (list integer) [1])",
                      onePoint,
                      g.infinity()),
                  accepts(
                      g,
                      "no scalar and one point",
                      "(con (list integer) [])",
                      onePoint,
                      g.infinity()));
            });
  }

  /** Each program, decoded as a script of each Plutus language at protocol version 11. */
  static Stream<Arguments> programsTheReferenceFailsInEveryLanguage() {
    return programsTheReferenceFails()
        .flatMap(p -> Arrays.stream(PlutusLanguage.values()).map(l -> Arguments.of(l, p)));
  }

  static Stream<Arguments> programsTheReferenceAcceptsInEveryLanguage() {
    return programsTheReferenceAccepts()
        .flatMap(p -> Arrays.stream(PlutusLanguage.values()).map(l -> Arguments.of(l, p)));
  }

  private static UplcAst.Program deBruijn(String source) {
    return UplcParser.toDeBruijn(UplcParser.parse(source));
  }

  private static CekMachine.EvalResult evalTextual(Program p) {
    return CekMachine.evaluateWithinBudget(deBruijn(p.source()).term(), BUDGET);
  }

  private static CekMachine.EvalResult evalFlat(Program p, PlutusLanguage language) {
    byte[] flat = UplcFlatEncoder.encode(deBruijn(p.source()));
    return CekMachine.evaluateWithinBudget(
        UplcFlatDecoder.decode(flat, language, 11).term(), BUDGET);
  }

  private static void assertFailsOnTheListType(Runnable evaluation) {
    var e = assertThrows(CekMachine.CekException.class, evaluation::run);
    assertTrue(
        e.getMessage().contains("type mismatch"),
        "evaluation must fail on the type of a list, got: " + e.getMessage());
  }

  private static void assertTrueResult(CekMachine.EvalResult result) {
    var con = assertInstanceOf(CekMachine.CekValue.Con.class, result.value());
    assertEquals(new UplcAst.Const.BoolValue(true), con.value());
  }

  @ParameterizedTest(name = "(−) textual: {0}")
  @MethodSource("programsTheReferenceFails")
  void textualProgramTheReferenceFailsIsRefused(Program p) {
    assertFailsOnTheListType(() -> evalTextual(p));
  }

  @ParameterizedTest(name = "(−) flat, {0} at protocol version 11: {1}")
  @MethodSource("programsTheReferenceFailsInEveryLanguage")
  void flatProgramTheReferenceFailsIsRefused(PlutusLanguage language, Program p) {
    assertFailsOnTheListType(() -> evalFlat(p, language));
  }

  @ParameterizedTest(name = "(+) textual: {0}")
  @MethodSource("programsTheReferenceAccepts")
  void textualProgramTheReferenceAcceptsEvaluates(Program p) {
    assertTrueResult(evalTextual(p));
  }

  @ParameterizedTest(name = "(+) flat, {0} at protocol version 11: {1}")
  @MethodSource("programsTheReferenceAcceptsInEveryLanguage")
  void flatProgramTheReferenceAcceptsEvaluates(PlutusLanguage language, Program p) {
    assertTrueResult(evalFlat(p, language));
  }
}
