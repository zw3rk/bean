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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Regression N12: {@code dropList} returns a list of the <em>same element type</em> as the list it
 * was given, whatever it drops.
 *
 * <p>The rule. A built-in list carries its element type, and {@code mkCons} unlifts its head as
 * that type. In IntersectMBO/plutus {@code
 * plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs} at 1.67.0.0 (cardano-ledger
 * a8202cd7f3 builds against {@code plutus-ledger-api >=1.67}, {@code
 * libs/cardano-ledger-core/cardano-ledger-core.cabal:143}, and calls the evaluator at {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:528-529, :548-549, :568-569}):
 *
 * <ul>
 *   <li>{@code DropList} ({@code :2323-2334}) rewraps its result with the type tag of its argument,
 *       {@code fromValueOf uniListA <$> ...}, in every branch: zero, some or all elements dropped;
 *   <li>{@code MkCons} ({@code :1672-1686}) compares the head's type with the element type, {@code
 *       DefaultUniList uniA' -> case uniA `geq` uniA' of}, and on {@code Nothing} throws "The type
 *       of the value does not match the type of elements in the list";
 *   <li>{@code MkNilData} ({@code :1860-1865}) is {@code () -> [Data]}.
 * </ul>
 *
 * The three denotations are the same code at 1.63.0.0, which cardano-node 11.0.1 builds against
 * ({@code :2320-2331}, {@code :1669-1683}, {@code :1857-1862}), and at the conformance-corpus pin
 * 252301c (same lines as 1.63.0.0). The ledger does not read the script's value: an evaluation
 * error fails the script and anything else passes it ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Evaluate.hs:374-380} at a8202cd7f3).
 *
 * <p>The defect. bean's {@code dropList} rebuilt its result as a list of <em>unknown</em> element
 * type unless the count was negative, and {@code mkCons} checks a head only against a
 * <em>known</em> element type. A list that had passed through {@code dropList} therefore took a
 * head of any type, where the reference evaluator fails the script: a phase-2 verdict that differs
 * from the network's.
 *
 * <p>Every (−) case is a program the reference evaluator fails; every (+) case is one it accepts
 * and that must keep evaluating. Upstream has the direct case as {@code
 * conformance/uplc/evaluation/builtin/semantics/mkCons/mkCons-fail}; no corpus case puts a {@code
 * dropList} in between.
 */
final class Regression_n12_droplist_keeps_element_type {

  private static UplcAst.Const call(UplcAst.BuiltinFunction f, UplcAst.Const... args) {
    return Builtins.evaluateBuiltin(f, List.of(args));
  }

  private static UplcAst.Const integer(long n) {
    return new UplcAst.Const.IntegerValue(BigInteger.valueOf(n));
  }

  /** {@code iData n}: a Data value. */
  private static UplcAst.Const data(long n) {
    return call(UplcAst.BuiltinFunction.I_DATA, integer(n));
  }

  /** {@code mkNilData ()}: the empty {@code list data}. */
  private static UplcAst.Const nilData() {
    return call(UplcAst.BuiltinFunction.MK_NIL_DATA, new UplcAst.Const.UnitValue());
  }

  /** {@code mkNilPairData ()}: the empty {@code list (pair data data)}. */
  private static UplcAst.Const nilPairData() {
    return call(UplcAst.BuiltinFunction.MK_NIL_PAIR_DATA, new UplcAst.Const.UnitValue());
  }

  /**
   * A {@code list data} built the way a script builds one: {@code mkCons} onto {@code mkNilData}.
   */
  private static UplcAst.Const dataList(long... values) {
    UplcAst.Const list = nilData();
    for (int i = values.length - 1; i >= 0; i--) {
      list = cons(data(values[i]), list);
    }
    return list;
  }

  private static UplcAst.Const cons(UplcAst.Const head, UplcAst.Const tail) {
    return call(UplcAst.BuiltinFunction.MK_CONS, head, tail);
  }

  private static UplcAst.Const drop(long n, UplcAst.Const list) {
    return call(UplcAst.BuiltinFunction.DROP_LIST, integer(n), list);
  }

  private static List<UplcAst.Const> elements(UplcAst.Const list) {
    return ((UplcAst.Const.ProtoList) list).elements();
  }

  /**
   * The numbers in a list of integers or of {@code iData} values, in order. A {@code DataValue}
   * holds a byte array and so has identity equality; comparing the numbers avoids that.
   */
  private static List<BigInteger> numbers(UplcAst.Const list) {
    return elements(list).stream()
        .map(
            e ->
                e instanceof UplcAst.Const.DataValue
                    ? call(UplcAst.BuiltinFunction.UN_I_DATA, e)
                    : e)
        .map(e -> ((UplcAst.Const.IntegerValue) e).value())
        .toList();
  }

  private static List<BigInteger> of(long... values) {
    return java.util.Arrays.stream(values).mapToObj(BigInteger::valueOf).toList();
  }

  /** {@code mkCons} must refuse {@code head} for {@code list}, and for the type-mismatch reason. */
  private static void assertConsRefused(UplcAst.Const head, UplcAst.Const list) {
    var e = assertThrows(IllegalArgumentException.class, () -> cons(head, list));
    assertTrue(
        e.getMessage().contains("element type mismatch"),
        "mkCons must fail on the element type, got: " + e.getMessage());
  }

  /**
   * Evaluate a textual UPLC program the way phase-2 does: parse, de Bruijn, then the CEK machine in
   * restricting mode under a budget far above what these programs spend.
   */
  private static CekMachine.EvalResult eval(String source) {
    UplcAst.Program program = UplcParser.toDeBruijn(UplcParser.parse(source));
    return CekMachine.evaluateWithinBudget(
        program.term(), new ExBudget(10_000_000_000L, 14_000_000L));
  }

  /** The program must fail in {@code mkCons}, on the element type. */
  private static void assertEvaluationFailsInMkCons(String source) {
    var e = assertThrows(CekMachine.CekException.class, () -> eval(source));
    assertTrue(
        e.getMessage().contains("element type mismatch"),
        "evaluation must fail in mkCons on the element type, got: " + e.getMessage());
  }

  private static final String DROP_ZERO_OF_NIL_DATA =
      "[ [ (force (builtin dropList)) (con integer 0) ] [ (builtin mkNilData) (con unit ()) ] ]";

  // ── (−) programs the reference evaluator fails ──────────────────────────

  @Test
  @DisplayName("(−) an integer does not cons onto dropList 0 of mkNilData")
  void integerOntoDropZeroOfNilDataFails() {
    // Dropping nothing from the empty list data leaves the empty list data. bean returned an empty
    // list of unknown element type, and the cons that mkNilData itself refuses went through.
    assertConsRefused(integer(3), drop(0, nilData()));
  }

  @Test
  @DisplayName("(−) an integer does not cons onto a list data with every element dropped")
  void integerOntoFullyDroppedDataListFails() {
    // The count reaches the length: the result is empty, and still a list data.
    assertConsRefused(integer(3), drop(2, dataList(1, 2)));
    assertConsRefused(integer(3), drop(7, dataList(1, 2)));
  }

  @Test
  @DisplayName("(−) an integer does not cons onto a list data with some elements dropped")
  void integerOntoPartlyDroppedDataListFails() {
    // The count is below the length: the remaining elements are still a list data.
    assertConsRefused(integer(3), drop(1, dataList(1, 2)));
  }

  @Test
  @DisplayName("(−) a Data does not cons onto dropList 0 of mkNilPairData")
  void dataOntoDropZeroOfNilPairDataFails() {
    assertConsRefused(data(3), drop(0, nilPairData()));
  }

  @Test
  @DisplayName("(−) the script fails when the mismatched cons is its result")
  void evaluationFailsWhenTheMismatchedConsIsTheResult() {
    // conformance mkCons-fail, with a dropList 0 between mkNilData and mkCons.
    assertEvaluationFailsInMkCons(
        "(program 1.0.0 [ [ (force (builtin mkCons)) (con integer 3) ] "
            + DROP_ZERO_OF_NIL_DATA
            + " ])");
  }

  @Test
  @DisplayName("(−) the script fails when the mismatched cons is computed and not returned")
  void evaluationFailsWhenTheMismatchedConsIsDiscarded() {
    // The verdict is success or failure of the evaluation, never the value: the builtin's error is
    // the only thing that fails this script.
    assertEvaluationFailsInMkCons(
        "(program 1.0.0 [ (lam x (con unit ())) [ [ (force (builtin mkCons)) (con integer 3) ] "
            + DROP_ZERO_OF_NIL_DATA
            + " ] ])");
  }

  // ── (+) programs the reference evaluator accepts — these must keep working ─

  @Test
  @DisplayName("(+) a Data conses onto dropList 0 of mkNilData")
  void dataOntoDropZeroOfNilDataSucceeds() {
    assertEquals(of(7), numbers(cons(data(7), drop(0, nilData()))));
  }

  @Test
  @DisplayName("(+) a Data conses onto a list data after some or all elements are dropped")
  void dataOntoDroppedDataListSucceeds() {
    assertEquals(of(7, 1, 2), numbers(cons(data(7), drop(0, dataList(1, 2)))));
    assertEquals(of(7, 2), numbers(cons(data(7), drop(1, dataList(1, 2)))));
    assertEquals(of(7), numbers(cons(data(7), drop(2, dataList(1, 2)))));
    assertEquals(of(7), numbers(cons(data(7), drop(7, dataList(1, 2)))));
  }

  @Test
  @DisplayName("(+) a pair conses onto dropList 0 of mkNilPairData")
  void pairOntoDropZeroOfNilPairDataSucceeds() {
    var pair = call(UplcAst.BuiltinFunction.MK_PAIR_DATA, data(1), data(2));
    var list = elements(cons(pair, drop(0, nilPairData())));
    assertEquals(1, list.size());
    assertSame(pair, list.get(0));
  }

  @Test
  @DisplayName("(+) dropList still drops exactly the requested prefix")
  void dropListStillDropsThePrefix() {
    var list = new UplcAst.Const.ProtoList(List.of(integer(11), integer(22), integer(33)));
    assertEquals(of(11, 22, 33), numbers(drop(-1, list)));
    assertEquals(of(11, 22, 33), numbers(drop(0, list)));
    assertEquals(of(22, 33), numbers(drop(1, list)));
    assertEquals(of(33), numbers(drop(2, list)));
    assertEquals(of(), numbers(drop(3, list)));
    assertEquals(of(), numbers(drop(4, list)));
    // A count above Long.MAX_VALUE is an ordinary "drop everything".
    var huge = new UplcAst.Const.IntegerValue(BigInteger.TWO.pow(64));
    assertEquals(of(), numbers(call(UplcAst.BuiltinFunction.DROP_LIST, huge, list)));
    // The same on a list data.
    assertEquals(of(1, 2, 3), numbers(drop(-1, dataList(1, 2, 3))));
    assertEquals(of(2, 3), numbers(drop(1, dataList(1, 2, 3))));
    assertEquals(of(), numbers(drop(3, dataList(1, 2, 3))));
  }

  @Test
  @DisplayName("(+) an integer conses onto an integer list after dropList")
  void integerOntoDroppedIntegerListSucceeds() {
    var list = new UplcAst.Const.ProtoList(List.of(integer(1), integer(2)));
    assertEquals(of(0, 2), numbers(cons(integer(0), drop(1, list))));
    assertEquals(of(0), numbers(cons(integer(0), drop(2, list))));
  }

  @Test
  @DisplayName("(+) the script succeeds when the head has the list's element type")
  void evaluationSucceedsWhenTheHeadMatches() {
    var result =
        eval(
            "(program 1.0.0 [ [ (force (builtin mkCons)) (con data (I 7)) ] "
                + DROP_ZERO_OF_NIL_DATA
                + " ])");
    assertEquals(of(7), numbers(((CekMachine.CekValue.Con) result.value()).value()));
  }
}
