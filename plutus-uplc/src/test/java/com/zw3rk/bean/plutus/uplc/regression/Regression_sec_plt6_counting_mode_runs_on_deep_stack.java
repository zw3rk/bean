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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * PLT-6 — the counting-mode {@code CekMachine.evaluateWithBudget} entry point ran on the caller's
 * thread with the caller's stack. Recursive {@code Data} builtins ({@code serialiseData} /
 * {@code equalsData} via {@code canonicalizeData} / {@code dataStructEquals}) recurse over
 * attacker-shaped {@code Data} up to {@code MAX_DATA_DEPTH}, so evaluating on a default platform
 * stack throws an unguarded {@code StackOverflowError} — a phase-2 DoS, and {@code -Xss}-dependent
 * (consensus-divergent) behaviour.
 *
 * <p>Oracle: the budgeted path ({@code evaluateWithinBudget}), which already runs on
 * {@code DeepStack}'s 128 MiB worker thread — counting mode must survive the same depth. The test
 * evaluates {@code serialiseData} over 30,000-deep {@code Data} on a 256 KiB-stack thread: the
 * pre-fix machine overflows that stack, the fixed one completes on the worker stack.
 */
final class Regression_sec_plt6_counting_mode_runs_on_deep_stack {

  /** 30,000 nested single-element definite arrays holding one integer, as Data CBOR. */
  private static byte[] deepDataCbor(int depth) {
    byte[] cbor = new byte[depth + 1];
    for (int i = 0; i < depth; i++) {
      cbor[i] = (byte) 0x81; // array(1)
    }
    cbor[depth] = 0x01; // integer 1
    return cbor;
  }

  @Test
  void countingModeSurvivesDeepDataOnASmallStack() throws Exception {
    UplcAst.Term term =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.SERIALISE_DATA.index()),
            new UplcAst.Term.Constant(new UplcAst.Const.DataValue(deepDataCbor(30_000))));
    AtomicReference<Object> result = new AtomicReference<>();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread small =
        new Thread(
            null,
            () -> {
              try {
                result.set(CekMachine.evaluateWithBudget(term));
              } catch (Throwable t) {
                failure.set(t);
              }
            },
            "plt6-small-stack",
            256L << 10);
    small.start();
    small.join(120_000);
    if (small.isAlive()) {
      small.interrupt();
      fail("counting-mode evaluation did not finish a 30,000-deep serialiseData");
    }
    if (failure.get() != null) {
      fail(
          "counting-mode evaluation must not blow the caller's stack: " + failure.get(),
          failure.get());
    }
    assertInstanceOf(CekMachine.EvalResult.class, result.get());
    CekMachine.EvalResult eval = (CekMachine.EvalResult) result.get();
    assertTrue(
        eval.value() instanceof CekMachine.CekValue.Con con
            && con.value() instanceof UplcAst.Const.ByteStringValue,
        "serialiseData must return bytes, got " + eval.value().getClass().getSimpleName());
  }
}
