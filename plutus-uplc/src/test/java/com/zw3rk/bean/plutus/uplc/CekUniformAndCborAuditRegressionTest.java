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

import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regressions for the adversarial audit findings on the uniform CEK loop, 32-element chunked
 * environment, and fast CBOR Data skipper.
 */
final class CekUniformAndCborAuditRegressionTest {

  /**
   * P0 regression: nested compact-tagged {@code Constr 0 [Constr 0 [...]]} ({@code d8 79 81 ...})
   * enters {@code skipValueFast} at odd depths through {@code skipChildFast}'s {@code 0xd8} arm.
   * {@code skipValueFast} must hop to {@code DeepStack} at {@code depth >= DEEP_HOP_DEPTH} rather
   * than {@code depth == DEEP_HOP_DEPTH}, or a 5,000-deep Data payload overflows the caller stack.
   */
  @Test
  void deepNestedCompactConstrSkipsViaDeepStackWithoutStackOverflow() {
    int depth = 5_000;
    byte[] cbor = new byte[depth * 3 + 1];
    int p = 0;
    for (int i = 0; i < depth; i++) {
      cbor[p++] = (byte) 0xd8;
      cbor[p++] = (byte) 0x79; // tag 121 => Constr 0
      cbor[p++] = (byte) 0x81; // definite 1-element array
    }
    cbor[p] = (byte) 0x00; // inner leaf I 0

    UplcAst.Const.ProtoPair outer = BuiltinCbor.decodeCborConstr(cbor);
    assertEquals(UplcAst.Const.IntegerValue.of(0L), outer.fst());
    UplcAst.Const.ProtoList fields = (UplcAst.Const.ProtoList) outer.snd();
    assertEquals(1, fields.elements().size());
    UplcAst.Const.DataValue child = (UplcAst.Const.DataValue) fields.elements().getFirst();
    assertEquals(cbor.length - 3, child.cbor().length);
  }

  /**
   * P1 regression: an exception thrown by {@code resolveLeaf} inside {@code computeConstrUniform}
   * must flush every leaf-field step charged up to and including the throwing field, matching
   * {@code runCore}'s exact 0-slippage {@code CostModel.total()}.
   */
  @Test
  void constrLeafExceptionFlushesExactZeroSlippageBudget() {
    UplcAst.Term unboundConstr =
        new UplcAst.Term.Constr(
            BigInteger.ZERO,
            List.of(
                new UplcAst.Term.Constant(UplcAst.Const.IntegerValue.of(1L)),
                new UplcAst.Term.Constant(UplcAst.Const.IntegerValue.of(2L)),
                UplcAst.Term.Variable.ofDeBruijn(99)));
    CostModel cm1 = new CostModel(new ExBudget(10_000_000L, 10_000_000L));
    assertThrows(
        CekMachine.CekException.class, () -> CekMachine.evaluateWithinBudget(unboundConstr, cm1));
    // startup + Constr + Constant + Constant + Variable = startup + 4 uniform steps
    ExBudget expected4 =
        new ExBudget(
            CostModel.MACHINE.startup().cpu() + 4L * CostModel.MACHINE.stepCpu()[0],
            CostModel.MACHINE.startup().memory() + 4L * CostModel.MACHINE.stepMem()[0]);
    assertEquals(expected4, cm1.total());

    UplcAst.Term badForceConstr =
        new UplcAst.Term.Constr(
            BigInteger.ZERO,
            List.of(
                new UplcAst.Term.Constant(UplcAst.Const.IntegerValue.of(1L)),
                new UplcAst.Term.Force(
                    UplcAst.Term.Builtin.of(UplcAst.BuiltinFunction.ADD_INTEGER))));
    CostModel cm2 = new CostModel(new ExBudget(10_000_000L, 10_000_000L));
    assertThrows(
        CekMachine.CekException.class, () -> CekMachine.evaluateWithinBudget(badForceConstr, cm2));
    // startup + Constr + Constant + Force + Builtin = startup + 4 uniform steps
    assertEquals(expected4, cm2.total());
  }

  /**
   * Verifies 32-element chunked {@code CekEnvironment} lookup across multiple chunk boundaries
   * (depths 1..70, spanning chunks at 32 and 64 plus partial tail).
   */
  @Test
  void chunkedEnvironmentLookupAcross32And64Boundaries() {
    int depth = 70;
    CekMachine.CekEnvironment env = CekMachine.CekEnvironment.EMPTY;
    for (int d = 1; d <= depth; d++) {
      env =
          new CekMachine.CekEnvironment(
              CekMachine.CekValue.Con.of(UplcAst.Const.IntegerValue.of(d)), env);
    }
    for (int ix = 1; ix <= depth; ix++) {
      CekMachine.CekValue v = env.lookup(ix);
      assertEquals(
          CekMachine.CekValue.Con.of(UplcAst.Const.IntegerValue.of(depth - ix + 1)),
          v,
          "mismatch at de Bruijn index " + ix);
    }
  }
}
