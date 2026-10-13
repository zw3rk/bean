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

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * C21 — {@code trace}'s first argument is unlifted as a string; only its second argument is opaque.
 *
 * <p>Oracle: {@code IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4}, {@code
 * plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:1622-1624}: {@code traceDenotation ::
 * Text -> a -> BuiltinResult a}. The slot is {@code Text}, not {@code Opaque}, so a non-string
 * constant (or a thunk) fails builtin application. The cardano-ledger pins carry no plutus-core
 * source; the type of {@code trace} is the same at both ledger revisions' plutus dependency.
 */
final class Regression_c21_trace_unlifts_its_string {

  private static UplcAst.Term con(UplcAst.Const c) {
    return new UplcAst.Term.Constant(c);
  }

  /** {@code [(force (builtin trace)) <first> <second>]}. */
  private static UplcAst.Term trace(UplcAst.Term first, UplcAst.Term second) {
    UplcAst.Term f =
        new UplcAst.Term.Force(new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.TRACE.index()));
    return new UplcAst.Term.Apply(new UplcAst.Term.Apply(f, first), second);
  }

  @Test
  void aNonStringFirstArgumentFails() {
    assertThrows(
        CekMachine.CekException.class,
        () ->
            CekMachine.evaluateOrThrow(
                trace(
                    con(new UplcAst.Const.IntegerValue(BigInteger.ONE)),
                    con(new UplcAst.Const.UnitValue()))));
  }

  @Test
  void aThunkFirstArgumentFails() {
    assertThrows(
        CekMachine.CekException.class,
        () ->
            CekMachine.evaluateOrThrow(
                trace(
                    new UplcAst.Term.Delay(con(new UplcAst.Const.StringValue("x"))),
                    con(new UplcAst.Const.UnitValue()))));
  }

  @Test
  void aStringFirstArgumentReturnsTheSecondUnchanged() {
    var v =
        CekMachine.evaluateOrThrow(
            trace(con(new UplcAst.Const.StringValue("x")), con(new UplcAst.Const.UnitValue())));
    var c = assertInstanceOf(CekMachine.CekValue.Con.class, v);
    assertInstanceOf(UplcAst.Const.UnitValue.class, c.value());
  }

  @Test
  void theSecondArgumentMayStillBeAThunk() {
    var v =
        CekMachine.evaluateOrThrow(
            new UplcAst.Term.Force(
                trace(
                    con(new UplcAst.Const.StringValue("x")),
                    new UplcAst.Term.Delay(
                        con(new UplcAst.Const.IntegerValue(BigInteger.valueOf(4)))))));
    var c = assertInstanceOf(CekMachine.CekValue.Con.class, v);
    assertEquals(new UplcAst.Const.IntegerValue(BigInteger.valueOf(4)), c.value());
  }
}
