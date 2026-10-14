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
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Regression X19 (writeBits): {@code writeBits} checks the type of its list of positions before its
 * elements, so an <em>empty</em> list of another type fails it.
 *
 * <p>The rule, in IntersectMBO/plutus at 1.67.0.0 (cardano-ledger a8202cd7f3 builds against {@code
 * plutus-ledger-api >=1.67}, {@code libs/cardano-ledger-core/cardano-ledger-core.cabal:143}, and
 * fails a script on any evaluation error, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Evaluate.hs:378-380}):
 *
 * <ul>
 *   <li>{@code WriteBits :: ByteString -> [Integer] -> Bool -> BuiltinResult ByteString}, in both
 *       semantics variants, {@code
 *       plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:2194-2224};
 *   <li>the list is unlifted by {@code readKnownConstant}, {@code
 *       plutus-core/plutus-core/src/PlutusCore/Builtin/KnownType.hs:310-323} (the default {@code
 *       readKnown}, {@code :423-426}; the list instance, {@code
 *       plutus-core/plutus-core/src/PlutusCore/Default/Universe.hs:428-430}): it compares the
 *       expected type tag {@code list integer} with the constant's whole type tag and fails with
 *       "Type mismatch" when they differ, before any element is looked at.
 * </ul>
 *
 * The same code is at plutus 1.63.0.0, which cardano-node 11.0.1 (the operator's relays,
 * cardano-ledger-conway 1.22.1.0, {@code plutus-ledger-api >=1.56}) builds against: {@code
 * Builtins.hs:2191-2221}, {@code KnownType.hs:310-323} and {@code :423-426}, {@code
 * Universe.hs:428-430}; the ledger verdict is {@code Evaluate.hs:390-392} there.
 *
 * <p>The defect. bean checked the positions one by one, so a list without elements passed whatever
 * its type and {@code writeBits} handed back its bytestring unchanged. The reference fails such a
 * script and bean evaluated it: a phase-2 verdict that differs from the network's. {@code
 * writeBits} is in batch 5: PlutusV3 from protocol version 10, PlutusV1 and PlutusV2 from 11
 * ({@code plutus-ledger-api/src/PlutusLedgerApi/Common/Versions.hs:317-340}).
 *
 * <p>Every (−) program is one the reference evaluator fails; every (+) program is its valid
 * neighbour, which must keep evaluating to the bytestring it names. Each runs from the textual
 * syntax and from flat bytes decoded the way the ledger decodes a script of each language at the
 * first protocol version that has {@code writeBits} for it.
 */
final class Regression_x19_writebits_checks_the_type_of_its_list {

  private static final ExBudget BUDGET = new ExBudget(10_000_000_000L, 14_000_000L);

  /** A program the reference evaluator fails, or a valid neighbour. */
  private record Program(String name, String source) {
    @Override
    public String toString() {
      return name;
    }
  }

  private static String writeBits(String bytes, String positions, boolean bit) {
    return "[ [ [ (builtin writeBits) (con bytestring #"
        + bytes
        + ") ] "
        + positions
        + " ] (con bool "
        + (bit ? "True" : "False")
        + ") ]";
  }

  private static Program fails(String name, String positions) {
    return new Program(name, "(program 1.0.0 " + writeBits("00", positions, true) + ")");
  }

  /** A program that is true exactly when writeBits evaluates to {@code expectedHex}. */
  private static Program accepts(
      String name, String bytes, String positions, boolean bit, String expectedHex) {
    return new Program(
        name,
        "(program 1.0.0 [ [ (builtin equalsByteString) "
            + writeBits(bytes, positions, bit)
            + " ] (con bytestring #"
            + expectedHex
            + ") ])");
  }

  static Stream<Program> programsTheReferenceFails() {
    return Stream.of(
        fails("the empty list of data", "(con (list data) [])"),
        fails("the empty list of booleans", "(con (list bool) [])"),
        fails("the empty list of lists of integers", "(con (list (list integer)) [])"),
        fails("mkNilData", "[ (builtin mkNilData) (con unit ()) ]"),
        fails("unListData of the empty list", "[ (builtin unListData) (con data (List [])) ]"));
  }

  static Stream<Program> programsTheReferenceAccepts() {
    return Stream.of(
        accepts("the empty list of integers", "00", "(con (list integer) [])", true, "00"),
        accepts("one position", "00", "(con (list integer) [0])", true, "01"),
        accepts("two positions cleared", "ff", "(con (list integer) [0, 7])", false, "7e"),
        accepts(
            "the tail of a list of integers",
            "00",
            "[ (force (builtin tailList)) (con (list integer) [5]) ]",
            true,
            "00"));
  }

  /** The first protocol version at which each language has writeBits. */
  private static final Object[][] LANGUAGE_AND_PROTOCOL_VERSION = {
    {PlutusLanguage.PLUTUS_V3, 10}, {PlutusLanguage.PLUTUS_V1, 11}, {PlutusLanguage.PLUTUS_V2, 11}
  };

  private static Stream<Arguments> inEveryLanguage(Stream<Program> programs) {
    return programs.flatMap(
        p -> Stream.of(LANGUAGE_AND_PROTOCOL_VERSION).map(lv -> Arguments.of(lv[0], lv[1], p)));
  }

  static Stream<Arguments> programsTheReferenceFailsInEveryLanguage() {
    return inEveryLanguage(programsTheReferenceFails());
  }

  static Stream<Arguments> programsTheReferenceAcceptsInEveryLanguage() {
    return inEveryLanguage(programsTheReferenceAccepts());
  }

  private static UplcAst.Program deBruijn(String source) {
    return UplcParser.toDeBruijn(UplcParser.parse(source));
  }

  private static CekMachine.EvalResult evalTextual(Program p) {
    return CekMachine.evaluateWithinBudget(deBruijn(p.source()).term(), BUDGET);
  }

  private static CekMachine.EvalResult evalFlat(
      Program p, PlutusLanguage language, int protocolMajor) {
    byte[] flat = UplcFlatEncoder.encode(deBruijn(p.source()));
    return CekMachine.evaluateWithinBudget(
        UplcFlatDecoder.decode(flat, language, protocolMajor).term(), BUDGET);
  }

  private static void assertFailsOnTheListType(Runnable evaluation) {
    var e = assertThrows(CekMachine.CekException.class, evaluation::run);
    assertTrue(
        e.getMessage().contains("type mismatch"),
        "evaluation must fail on the type of the list, got: " + e.getMessage());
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

  @ParameterizedTest(name = "(−) flat, {0} at protocol version {1}: {2}")
  @MethodSource("programsTheReferenceFailsInEveryLanguage")
  void flatProgramTheReferenceFailsIsRefused(
      PlutusLanguage language, int protocolMajor, Program p) {
    assertFailsOnTheListType(() -> evalFlat(p, language, protocolMajor));
  }

  @ParameterizedTest(name = "(+) textual: {0}")
  @MethodSource("programsTheReferenceAccepts")
  void textualProgramTheReferenceAcceptsEvaluates(Program p) {
    assertTrueResult(evalTextual(p));
  }

  @ParameterizedTest(name = "(+) flat, {0} at protocol version {1}: {2}")
  @MethodSource("programsTheReferenceAcceptsInEveryLanguage")
  void flatProgramTheReferenceAcceptsEvaluates(
      PlutusLanguage language, int protocolMajor, Program p) {
    assertTrueResult(evalFlat(p, language, protocolMajor));
  }
}
