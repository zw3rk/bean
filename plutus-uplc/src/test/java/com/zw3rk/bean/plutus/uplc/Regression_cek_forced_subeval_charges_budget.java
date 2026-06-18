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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Regression: the CEK machine must charge execution budget for a builtin argument that is a delayed
 * thunk forced during builtin evaluation.
 *
 * <p>Before the fix, {@code forceToConst} drove a <em>second, duplicate</em> stepper that took no
 * {@link CostModel} (and passed {@code null} into {@code handleReturn}), so the entire forced
 * sub-evaluation ran uncharged — a latent correctness gap in a consensus-critical phase-2 budget
 * evaluator (and the seam where the two steppers had already drifted). The single-stepper fix
 * threads the cost model through, so the work is charged exactly as the canonical evaluator does.
 *
 * <p>Construction: {@code [(builtin addInteger) (delay BODY) (con integer 3)]}. The outer machine
 * evaluates {@code (delay BODY)} to a thunk <em>without</em> entering BODY, so the outer cost is
 * identical regardless of BODY's size. Only when {@code addInteger} forces its first argument is
 * BODY evaluated — therefore a larger BODY may only cost more if that forced sub-evaluation is
 * charged. With the duplicate (uncharged) stepper the two budgets were equal; with the single
 * charged stepper the deeper BODY costs strictly more.
 */
final class Regression_cek_forced_subeval_charges_budget {

  private static UplcAst.Term conInt(long v) {
    return new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.valueOf(v)));
  }

  private static UplcAst.Term app(UplcAst.Term f, UplcAst.Term a) {
    return new UplcAst.Term.Apply(f, a);
  }

  private static UplcAst.Term delay(UplcAst.Term b) {
    return new UplcAst.Term.Delay(b);
  }

  private static UplcAst.Term force(UplcAst.Term b) {
    return new UplcAst.Term.Force(b);
  }

  /** addInteger is builtin index 0. */
  private static UplcAst.Term addInteger() {
    return new UplcAst.Term.Builtin(0);
  }

  /** [(builtin addInteger) (delay body) (con integer 3)] — forces arg0's thunk during eval. */
  private static UplcAst.Term addWithDelayedArg(UplcAst.Term body) {
    return app(app(addInteger(), delay(body)), conInt(3));
  }

  @Test
  @DisplayName("forcing a delayed builtin argument charges budget; deeper body costs strictly more")
  void forcedSubEvaluationIsCharged() {
    // addWithDelayedArg wraps its body in one (delay …), so arg0 is doubly-delayed and is forced
    // (once) during builtin evaluation. The forced run evaluates `body` with one Force frame, so
    // `body` must itself reduce to a forceable thunk.
    //
    // bodyA = (delay 5)               → arg0 = (delay (delay 5)); forced run charges Delay+Const.
    UplcAst.Term bodyA = delay(conInt(5));
    // bodyB = (force (delay (delay 5))) → arg0 = (delay (force (delay (delay 5)))); the inner force
    // peels one layer and the pre-pushed Force peels the other, so it still reduces to the constant
    // 5 — but charges two extra terms (Force+Delay) inside the forced sub-evaluation.
    UplcAst.Term bodyB = force(delay(delay(conInt(5))));

    var resultA = CekMachine.evaluateWithBudget(addWithDelayedArg(bodyA));
    var resultB = CekMachine.evaluateWithBudget(addWithDelayedArg(bodyB));

    // Both compute 5 + 3 = 8 (the forced thunk reduces to 5).
    assertEquals(BigInteger.valueOf(8), intOf(resultA.value()));
    assertEquals(BigInteger.valueOf(8), intOf(resultB.value()));

    // The deeper forced body must cost strictly more — proving the forced sub-evaluation is charged
    // (with the old duplicate, uncharged stepper these budgets were equal).
    assertTrue(
        resultB.budget().cpu() > resultA.budget().cpu(),
        "expected deeper forced body to cost more CPU: A="
            + resultA.budget().cpu()
            + " B="
            + resultB.budget().cpu());
    assertTrue(
        resultB.budget().memory() >= resultA.budget().memory(),
        "expected deeper forced body to cost at least as much memory: A="
            + resultA.budget().memory()
            + " B="
            + resultB.budget().memory());
  }

  private static BigInteger intOf(CekMachine.CekValue v) {
    return ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) v).value()).value();
  }
}
