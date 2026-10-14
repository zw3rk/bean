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

import com.zw3rk.bean.plutus.uplc.Builtins;
import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * P-ARRLENIENT — {@code indexArray} and {@code lengthOfArray} must reject a {@code list}.
 *
 * <p><b>Reference.</b> Upstream's denotations unlift a {@code Vector}, and anything that is not a
 * {@code DefaultUniArray} is a structural unlifting error — an evaluation failure
 * ({@code PlutusCore/Default/Builtins.hs} @ {@code 252301c}):
 *
 * <pre>
 *   toBuiltinMeaning _semvar LengthOfArray =
 *     let lengthOfArrayDenotation :: SomeConstant uni (Vector a) -&gt; BuiltinResult Int
 *         lengthOfArrayDenotation (SomeConstant (Some (ValueOf uni vec))) =
 *           case uni of
 *             DefaultUniArray _uniA -&gt; pure $ Vector.length vec
 *             _ -&gt; throwError $ structuralUnliftingError "Expected an array but got something else"
 *
 *   toBuiltinMeaning _semvar IndexArray =
 *     let indexArrayDenotation :: SomeConstant uni (Vector a) -&gt; Int -&gt; BuiltinResult (Opaque val a)
 *         indexArrayDenotation (SomeConstant (Some (ValueOf uni vec))) n =
 *           case uni of
 *             DefaultUniArray arg -&gt; ...
 *             _ -&gt; throwError $ structuralUnliftingError "Expected an array but got something else"
 * </pre>
 *
 * <p>bean's {@code getArrayElements} instead accepted a {@code ProtoList} as well, on the reasoning
 * that arrays are produced from lists by {@code listToArray} and the two share an element
 * representation. But nothing legitimate ever hands these builtins a list: {@code listToArray}
 * builds a {@code ProtoArray} ({@code Builtins.listToArray}), the textual parser builds one for
 * {@code (con (array T) …)} ({@code UplcParser}), and so does the flat decoder for the array type
 * tag ({@code UplcFlatDecoder}). The leniency only ever admitted scripts upstream rejects — a
 * result divergence, reachable by anyone who can post a V3 script at PV11.
 *
 * <p>{@code listToArray} itself is the converse and is unchanged: it takes a {@code list} and must
 * keep doing so.
 */
final class Regression_p_arrlenient_array_builtins_reject_a_list {

  private static UplcAst.Const.ProtoList list() {
    return new UplcAst.Const.ProtoList(
        UplcAst.Type.INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(BigInteger.ONE),
            new UplcAst.Const.IntegerValue(BigInteger.TWO),
            new UplcAst.Const.IntegerValue(BigInteger.valueOf(3))));
  }

  private static UplcAst.Const.ProtoArray array() {
    return new UplcAst.Const.ProtoArray(list().elements());
  }

  /** The red case: a {@code list} handed to {@code lengthOfArray} must fail, not return 3. */
  @Test
  void lengthOfArrayRejectsAList() {
    CekMachine.CekException ex =
        assertThrows(
            CekMachine.CekException.class,
            () ->
                Builtins.evaluateBuiltin(
                    UplcAst.BuiltinFunction.LENGTH_OF_ARRAY, List.of(list())),
            "upstream fails to unlift a list as an array");
    assertTrue(
        ex.getMessage().contains("expected array"),
        "expected an array-unlifting failure, got: " + ex.getMessage());
  }

  /** The red case: a {@code list} handed to {@code indexArray} must fail, not return element 1. */
  @Test
  void indexArrayRejectsAList() {
    CekMachine.CekException ex =
        assertThrows(
            CekMachine.CekException.class,
            () ->
                Builtins.evaluateBuiltin(
                    UplcAst.BuiltinFunction.INDEX_ARRAY,
                    List.of(list(), new UplcAst.Const.IntegerValue(BigInteger.ONE))),
            "upstream fails to unlift a list as an array");
    assertTrue(
        ex.getMessage().contains("expected array"),
        "expected an array-unlifting failure, got: " + ex.getMessage());
  }

  /** A genuine array keeps working — this is the behaviour the conformance corpus pins. */
  @Test
  void aGenuineArrayStillWorks() {
    assertEquals(
        new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)),
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.LENGTH_OF_ARRAY, List.of(array())),
        "lengthOfArray on a real array must be unchanged");
    assertEquals(
        new UplcAst.Const.IntegerValue(BigInteger.TWO),
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.INDEX_ARRAY,
            List.of(array(), new UplcAst.Const.IntegerValue(BigInteger.ONE))),
        "indexArray on a real array must be unchanged");
  }

  /** {@code listToArray} is the converse: it takes a list, and must still accept one. */
  @Test
  void listToArrayStillTakesAList() {
    var result = Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.LIST_TO_ARRAY, List.of(list()));
    assertEquals(
        array().elements(),
        assertInstanceOf(UplcAst.Const.ProtoArray.class, result).elements(),
        "listToArray must still convert a list into an array");
  }

  /** The array builtins composed with {@code listToArray} — the only legitimate route. */
  @Test
  void listToArrayThenIndexArrayStillComposes() {
    UplcAst.Const arr =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.LIST_TO_ARRAY, List.of(list()));
    assertEquals(
        new UplcAst.Const.IntegerValue(BigInteger.valueOf(3)),
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.LENGTH_OF_ARRAY, List.of(arr)),
        "the listToArray -> lengthOfArray composition must be unchanged");
  }
}
