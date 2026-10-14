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
 * Regression X19 (Data): {@code listData}, {@code constrData} and {@code mapData} check the type of
 * their list before its elements, so an <em>empty</em> list of another type fails them.
 *
 * <p>The rule, in IntersectMBO/plutus at 1.67.0.0 (cardano-ledger a8202cd7f3 builds against {@code
 * plutus-ledger-api >=1.67}, {@code libs/cardano-ledger-core/cardano-ledger-core.cabal:143}, and
 * fails a script on any evaluation error, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Evaluate.hs:378-380}):
 *
 * <ul>
 *   <li>the three builtins take a Haskell list of one type: {@code ConstrData :: Word64 -> [Data]
 *       -> Data} (from van Rossem; {@code Integer -> [Data] -> Data} before), {@code MapData ::
 *       [(Data, Data)] -> Data}, {@code ListData :: [Data] -> Data}, {@code
 *       plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:1740-1768};
 *   <li>such an argument is unlifted by {@code readKnownConstant}, {@code
 *       plutus-core/plutus-core/src/PlutusCore/Builtin/KnownType.hs:310-323} (the default {@code
 *       readKnown}, {@code :423-426}; the list instance, {@code
 *       plutus-core/plutus-core/src/PlutusCore/Default/Universe.hs:428-430}): it compares the
 *       expected type tag with the constant's whole type tag ({@code uniExp `geqL` uniAct}) and
 *       fails with "Type mismatch" when they differ, before any element is looked at.
 * </ul>
 *
 * The same code is at plutus 1.63.0.0, which cardano-node 11.0.1 (the operator's relays,
 * cardano-ledger-conway 1.22.1.0, {@code plutus-ledger-api >=1.56}) builds against: {@code
 * Builtins.hs:1737-1765}, {@code KnownType.hs:310-323} and {@code :423-426}, {@code
 * Universe.hs:428-430}; the ledger verdict is {@code Evaluate.hs:390-392} there.
 *
 * <p>The defect. bean checked the elements one by one, so a list without elements passed whatever
 * its type: {@code listData (con (list integer) [])} gave {@code List []}, {@code mapData (con
 * (list data) [])} gave {@code Map []}. The reference fails such a script and bean evaluated it: a
 * phase-2 verdict that differs from the network's. The three builtins are in the first batch, so
 * this is reachable in every Plutus language at protocol version 10.
 *
 * <p>Every (−) program is one the reference evaluator fails; every (+) program is its valid
 * neighbour, which must keep evaluating to the Data it names. Each runs from the textual syntax and
 * from flat bytes decoded the way the ledger decodes a script of each Plutus language at protocol
 * version 10.
 */
final class Regression_x19_data_builtins_check_the_type_of_their_list {

  private static final ExBudget BUDGET = new ExBudget(10_000_000_000L, 14_000_000L);

  /** A program the reference evaluator fails, or a valid neighbour and the Data it evaluates to. */
  private record Program(String name, String source, String expectedData) {
    @Override
    public String toString() {
      return name;
    }
  }

  private static final String NIL_DATA = "[ (builtin mkNilData) (con unit ()) ]";
  private static final String NIL_PAIR_DATA = "[ (builtin mkNilPairData) (con unit ()) ]";
  private static final String UN_LIST_EMPTY = "[ (builtin unListData) (con data (List [])) ]";
  private static final String UN_MAP_EMPTY = "[ (builtin unMapData) (con data (Map [])) ]";
  private static final String CONSTR_FIELDS =
      "[ (force (force (builtin sndPair))) [ (builtin unConstrData) (con data (Constr 0 [])) ] ]";

  private static String listData(String list) {
    return "[ (builtin listData) " + list + " ]";
  }

  private static String mapData(String list) {
    return "[ (builtin mapData) " + list + " ]";
  }

  private static String constrData(String list) {
    return "[ [ (builtin constrData) (con integer 0) ] " + list + " ]";
  }

  private static Program fails(String name, String term) {
    return new Program(name, "(program 1.0.0 " + term + ")", null);
  }

  /** A program that is true exactly when {@code term} evaluates to {@code expectedData}. */
  private static Program accepts(String name, String term, String expectedData) {
    return new Program(
        name,
        "(program 1.0.0 [ [ (builtin equalsData) " + term + " ] (con data " + expectedData + ") ])",
        expectedData);
  }

  static Stream<Program> programsTheReferenceFails() {
    return Stream.of(
        fails("listData of the empty list of integers", listData("(con (list integer) [])")),
        fails(
            "listData of the empty list of lists of data", listData("(con (list (list data)) [])")),
        fails(
            "listData of the empty list of pairs of data",
            listData("(con (list (pair data data)) [])")),
        fails("listData of mkNilPairData", listData(NIL_PAIR_DATA)),
        fails("listData of unMapData of the empty map", listData(UN_MAP_EMPTY)),
        fails("mapData of the empty list of data", mapData("(con (list data) [])")),
        fails(
            "mapData of the empty list of pairs of integers",
            mapData("(con (list (pair integer integer)) [])")),
        fails(
            "mapData of the empty list of pairs of a data and an integer",
            mapData("(con (list (pair data integer)) [])")),
        fails("mapData of mkNilData", mapData(NIL_DATA)),
        fails("mapData of unListData of the empty list", mapData(UN_LIST_EMPTY)),
        fails("mapData of the fields of unConstrData", mapData(CONSTR_FIELDS)),
        fails("constrData of the empty list of integers", constrData("(con (list integer) [])")),
        fails(
            "constrData of the empty list of bytestrings",
            constrData("(con (list bytestring) [])")),
        fails("constrData of mkNilPairData", constrData(NIL_PAIR_DATA)),
        fails("constrData of unMapData of the empty map", constrData(UN_MAP_EMPTY)));
  }

  static Stream<Program> programsTheReferenceAccepts() {
    return Stream.of(
        accepts(
            "listData of the empty list of data", listData("(con (list data) [])"), "(List [])"),
        accepts("listData of a list of data", listData("(con (list data) [I 1])"), "(List [I 1])"),
        accepts("listData of mkNilData", listData(NIL_DATA), "(List [])"),
        accepts("listData of unListData of the empty list", listData(UN_LIST_EMPTY), "(List [])"),
        accepts("listData of the fields of unConstrData", listData(CONSTR_FIELDS), "(List [])"),
        accepts(
            "mapData of the empty list of pairs of data",
            mapData("(con (list (pair data data)) [])"),
            "(Map [])"),
        accepts(
            "mapData of a list of pairs of data",
            mapData("(con (list (pair data data)) [(I 1, I 2)])"),
            "(Map [(I 1, I 2)])"),
        accepts("mapData of mkNilPairData", mapData(NIL_PAIR_DATA), "(Map [])"),
        accepts("mapData of unMapData of the empty map", mapData(UN_MAP_EMPTY), "(Map [])"),
        accepts(
            "constrData of the empty list of data",
            constrData("(con (list data) [])"),
            "(Constr 0 [])"),
        accepts(
            "constrData of a list of data",
            constrData("(con (list data) [I 1])"),
            "(Constr 0 [I 1])"),
        accepts("constrData of mkNilData", constrData(NIL_DATA), "(Constr 0 [])"),
        accepts(
            "constrData of unListData of the empty list",
            constrData(UN_LIST_EMPTY),
            "(Constr 0 [])"),
        accepts(
            "constrData of the fields of unConstrData",
            constrData(CONSTR_FIELDS),
            "(Constr 0 [])"));
  }

  /** Each program, decoded as a script of each Plutus language at protocol version 10. */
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
        UplcFlatDecoder.decode(flat, language, 10).term(), BUDGET);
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

  @ParameterizedTest(name = "(−) flat, {0} at protocol version 10: {1}")
  @MethodSource("programsTheReferenceFailsInEveryLanguage")
  void flatProgramTheReferenceFailsIsRefused(PlutusLanguage language, Program p) {
    assertFailsOnTheListType(() -> evalFlat(p, language));
  }

  @ParameterizedTest(name = "(+) textual: {0}")
  @MethodSource("programsTheReferenceAccepts")
  void textualProgramTheReferenceAcceptsEvaluates(Program p) {
    assertTrueResult(evalTextual(p));
  }

  @ParameterizedTest(name = "(+) flat, {0} at protocol version 10: {1}")
  @MethodSource("programsTheReferenceAcceptsInEveryLanguage")
  void flatProgramTheReferenceAcceptsEvaluates(PlutusLanguage language, Program p) {
    assertTrueResult(evalFlat(p, language));
  }
}
