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

import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * PLUTUS-5 — locks the invariant the {@code CekMachine.evalBuiltin} special-builtin path relies on:
 * every builtin in {@code isSpecialBuiltin} ({@code ifThenElse}, {@code chooseUnit}, {@code trace},
 * {@code chooseList}, {@code chooseData}) is {@code constant_cost} in the cost model, so its budget
 * is independent of argument sizes and is safe to charge from an <em>empty</em> size vector
 * ({@code addBuiltinCost(builtin, List.of())}).
 *
 * <p>This is a <b>defensive-invariant</b> test, not a red-first bug repro: the invariant already
 * holds for variant E, and the {@code CekMachine} change is a guard that converts a future violation
 * into a clear {@link IllegalStateException} rather than an opaque {@code
 * ArrayIndexOutOfBoundsException}. If a future model change (or a new special builtin) makes a cost
 * function size-dependent, this test fails here — and the runtime guard would fire in the same
 * scenario.
 */
final class SpecialBuiltinConstantCostTest {

  /** The special-builtin set, kept in lockstep with {@code CekMachine.isSpecialBuiltin}. */
  private static final List<UplcAst.BuiltinFunction> SPECIAL =
      List.of(
          UplcAst.BuiltinFunction.IF_THEN_ELSE,
          UplcAst.BuiltinFunction.CHOOSE_UNIT,
          UplcAst.BuiltinFunction.TRACE,
          UplcAst.BuiltinFunction.CHOOSE_LIST,
          UplcAst.BuiltinFunction.CHOOSE_DATA);

  /**
   * Argument constants spanning a range of {@link ExMemory#memUsage} sizes — a small int, a large
   * multi-word int, and a long byte string — used to prove the cost does not vary with them.
   */
  private static final List<UplcAst.Const> VARYING_ARGS =
      List.of(
          new UplcAst.Const.IntegerValue(BigInteger.ZERO),
          new UplcAst.Const.IntegerValue(BigInteger.ONE.shiftLeft(4096)),
          new UplcAst.Const.ByteStringValue(new byte[4096]));

  @Test
  void everySpecialBuiltinIsConstantCost() {
    // constant_cost ⇒ cost([]) == cost([any args of any sizes]). This is exactly the property the
    // empty-size-vector charge in evalBuiltin depends on. A size-dependent shape (linear_in_x, …)
    // reads sizes[i], so it would either differ across these arg sets or throw on the empty vector.
    for (UplcAst.BuiltinFunction fn : SPECIAL) {
      ExBudget empty = BuiltinCostModel.DEFAULT.cost(fn, List.of());
      ExBudget varying = BuiltinCostModel.DEFAULT.cost(fn, VARYING_ARGS);
      assertEquals(
          empty,
          varying,
          fn + " must be constant_cost (independent of argument sizes) for the special path");
    }
  }

  @Test
  void specialBuiltinsChargeTheExpectedConstantBudget() {
    // The exact variant-E constants (builtinCostModelE.json): a change to these coefficients still
    // keeps the special path valid (constant_cost), but pins the values so a silent drift is caught.
    assertBudget(UplcAst.BuiltinFunction.IF_THEN_ELSE, 76049, 1);
    assertBudget(UplcAst.BuiltinFunction.CHOOSE_UNIT, 61462, 4);
    assertBudget(UplcAst.BuiltinFunction.TRACE, 59498, 32);
    assertBudget(UplcAst.BuiltinFunction.CHOOSE_LIST, 132994, 32);
    assertBudget(UplcAst.BuiltinFunction.CHOOSE_DATA, 94375, 32);
  }

  private static void assertBudget(UplcAst.BuiltinFunction fn, long cpu, long memory) {
    // Charged exactly as evalBuiltin does — from an empty size vector.
    assertEquals(new ExBudget(cpu, memory), BuiltinCostModel.DEFAULT.cost(fn, List.of()), fn + " cost");
  }
}
