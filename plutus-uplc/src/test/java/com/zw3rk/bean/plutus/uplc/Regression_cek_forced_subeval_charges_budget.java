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
 * Regression: the CEK machine must charge execution budget for the work inside a forced thunk that
 * feeds a strict builtin argument.
 *
 * <p>History, and why the fixture changed. The original defect was that {@code forceToConst} drove
 * a <em>second, duplicate</em> stepper taking no {@link CostModel}, so a delayed builtin argument's
 * sub-evaluation ran entirely uncharged — a latent correctness gap in a consensus-critical phase-2
 * budget evaluator. That was fixed by threading the cost model through the single stepper, and the
 * fixture used to be {@code [(builtin addInteger) (delay BODY) (con integer 3)]}.
 *
 * <p>AR2-06 then removed the {@code forceToConst} re-entry altogether: upstream's {@code asConstant}
 * (IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4,
 * {@code untyped-plutus-core/src/UntypedPlutusCore/Evaluation/Machine/Cek/Internal.hs:711-713})
 * throws {@code notAConstant} on a {@code VDelay} rather than forcing it, so a bare {@code (delay
 * …)} in a strict argument slot is now an evaluation error and the old fixture is a shape upstream
 * refuses. The budget property survives on a shape upstream <em>accepts</em>: {@code force} is what
 * legitimately peels a thunk, and the work under it must still be charged.
 *
 * <p>Construction: {@code [(builtin addInteger) (force (delay BODY)) (con integer 3)]}. The forced
 * thunk's contents are evaluated by the one driver loop; a deeper BODY reaching the same constant
 * must therefore cost strictly more CPU while producing the same answer. If the {@code Force}
 * frame's continuation were ever to skip {@code addTermCost} — the same class of gap as the removed
 * duplicate stepper — the two budgets would be equal again and this fails.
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

  /** [(builtin addInteger) (force (delay body)) (con integer 3)] — arg0 is a forced thunk. */
  private static UplcAst.Term addWithForcedThunkArg(UplcAst.Term body) {
    return app(app(addInteger(), force(delay(body))), conInt(3));
  }

  @Test
  @DisplayName("work inside a forced thunk charges budget; a deeper body costs strictly more")
  void forcedSubEvaluationIsCharged() {
    // addWithForcedThunkArg wraps its body in (force (delay …)) — the upstream-accepted way to hand
    // a thunk's contents to a strict builtin argument. `body` is evaluated only after the Force
    // frame peels the thunk, so a deeper body may only cost more if that work is charged.
    //
    // bodyA = 5                     → arg0 = (force (delay 5)).
    UplcAst.Term bodyA = conInt(5);
    // bodyB = (force (delay 5))     → arg0 = (force (delay (force (delay 5)))); reduces to the same
    // constant 5 but charges two extra terms (Force+Delay) under the outer force.
    UplcAst.Term bodyB = force(delay(conInt(5)));

    var resultA = CekMachine.evaluateWithBudget(addWithForcedThunkArg(bodyA));
    var resultB = CekMachine.evaluateWithBudget(addWithForcedThunkArg(bodyB));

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
