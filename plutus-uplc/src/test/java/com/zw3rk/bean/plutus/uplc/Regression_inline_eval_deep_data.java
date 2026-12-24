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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Guards the inline-eval contract: {@link CekMachine#evaluateWithinBudget} runs on the caller's
 * thread and only the recursive Data walkers hop to the 128 MiB {@link DeepStack} worker once
 * their nesting passes the inline threshold. Deep-but-in-cap Data (an ~8 000-deep redeemer shape)
 * must still evaluate from an ordinary test thread with no {@code StackOverflowError}, and
 * over-cap Data must still fail closed with {@link CekMachine.CekException} at exactly {@code
 * MAX_DATA_DEPTH} — the hop must not weaken the cap.
 */
final class Regression_inline_eval_deep_data {

  /** An {@code n}-deep node-backed Constr-0 chain over the integer-0 leaf. */
  private static UplcAst.Const.DataValue deepNode(int n, byte leaf) {
    UplcAst.Const.DataValue d =
        UplcAst.Const.DataValue.fromOwnedBytes(new byte[] {leaf});
    for (int i = 0; i < n; i++) {
      d =
          UplcAst.Const.DataValue.constrNode(
              BigInteger.ZERO, new UplcAst.Const.ProtoList(List.of(d)));
    }
    return d;
  }

  /** An {@code n}-deep single-field Constr-0 Data encoding: {@code (D8 79 81)^n} then int 0. */
  private static byte[] deepConstrData(int n) {
    byte[] b = new byte[3 * n + 1];
    for (int i = 0; i < n; i++) {
      b[3 * i] = (byte) 0xD8;
      b[3 * i + 1] = (byte) 0x79;
      b[3 * i + 2] = (byte) 0x81;
    }
    b[3 * n] = 0x00;
    return b;
  }

  @Test
  @Timeout(60)
  void deepNodeEqualityFromCallerThread() {
    // 8 000-deep node-backed Data: past any default platform stack, well within the cap.
    var a = deepNode(8_000, (byte) 0);
    var b = deepNode(8_000, (byte) 0);
    var c = deepNode(8_000, (byte) 1);
    assertTrue(DataNodes.equal(a, b));
    assertFalse(DataNodes.equal(a, c));
  }

  @Test
  @Timeout(60)
  void overCapNodeEqualityFailsClosedFromCallerThread() {
    var a = deepNode(BuiltinCbor.MAX_DATA_DEPTH + 1, (byte) 0);
    var b = deepNode(BuiltinCbor.MAX_DATA_DEPTH + 1, (byte) 0);
    assertThrows(CekMachine.CekException.class, () -> DataNodes.equal(a, b));
  }

  @Test
  @Timeout(60)
  void overCapSerialiseEvalFailsClosedFromCallerThread() {
    UplcAst.Term term =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.SERIALISE_DATA.index()),
            new UplcAst.Term.Constant(
                new UplcAst.Const.DataValue(
                    deepConstrData(BuiltinCbor.MAX_DATA_DEPTH + 1))));
    ExBudget huge = new ExBudget(Long.MAX_VALUE, Long.MAX_VALUE);
    assertThrows(
        CekMachine.CekException.class, () -> CekMachine.evaluateWithinBudget(term, huge));
  }

  @Test
  @Timeout(60)
  void deepSerialiseEvalSucceedsFromCallerThread() {
    byte[] deep = deepConstrData(8_000);
    UplcAst.Term term =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.SERIALISE_DATA.index()),
            new UplcAst.Term.Constant(new UplcAst.Const.DataValue(deep)));
    ExBudget huge = new ExBudget(Long.MAX_VALUE, Long.MAX_VALUE);
    var result = CekMachine.evaluateWithinBudget(term, huge);
    // Canonical form per level: tag head (2) + indefinite-array open/close (2); leaf int = 1.
    assertEquals(
        4L * 8_000 + 1,
        ((UplcAst.Const.ByteStringValue) ((CekMachine.CekValue.Con) result.value()).value())
            .bytes()
            .length);
  }
}
