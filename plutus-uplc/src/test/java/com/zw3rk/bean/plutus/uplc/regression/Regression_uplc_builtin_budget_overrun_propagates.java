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

import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import org.junit.jupiter.api.Test;

/**
 * Regression (P-U4, lode/research/fuzzing/uplc-attack-surface.md): a builtin's cost is charged
 * inside {@code evalBuiltin}, which runs inside {@code applyFunToArg}'s {@code catch
 * (RuntimeException)}. That catch-all used to swallow the {@link CostModel.BudgetExhausted} thrown
 * when a builtin's charge overruns the declared budget and rewrap it as a generic {@code
 * CekException} ("Builtin … failed"), contradicting {@code BudgetExhausted}'s documented contract
 * ("propagates out of the CEK loop, which does not catch it"). Budget exhaustion must surface as
 * {@code BudgetExhausted} — exactly as a per-step overrun in {@code addTermCost} does — so the
 * charge-before-allocate guard (U-5) is observable and a budget overrun is never masked as a script
 * error.
 *
 * <p>Self-calibrating: evaluate once unbounded to learn the exact spend {@code M}, then re-evaluate
 * with the memory ceiling at {@code M - 1}. The final charge (the saturated builtin, charged before
 * it allocates) tips the budget over, so it must throw {@code BudgetExhausted} (pre-fix: a {@code
 * CekException}).
 */
final class Regression_uplc_builtin_budget_overrun_propagates {

  @Test
  void builtinCostOverrunThrowsBudgetExhaustedNotCekException() {
    // [ [ (builtin appendByteString) #<64 bytes> ] #<64 bytes> ] — a single saturated builtin whose
    // memory cost is the last (and largest) charge of the evaluation.
    String bs = "(con bytestring #" + "ab".repeat(64) + ")";
    UplcAst.Term term =
        UplcParser.toDeBruijn(
                UplcParser.parse(
                    "(program 1.0.0 [ [ (builtin appendByteString) " + bs + " ] " + bs + " ])"))
            .term();

    long memSpent =
        CekMachine.evaluateWithinBudget(term, new ExBudget(Long.MAX_VALUE, Long.MAX_VALUE))
            .budget()
            .memory();

    // One memory unit short of the exact spend ⇒ the final builtin charge overruns the ceiling.
    ExBudget tooTight = new ExBudget(Long.MAX_VALUE, memSpent - 1);
    assertThrows(
        CostModel.BudgetExhausted.class, () -> CekMachine.evaluateWithinBudget(term, tooTight));
  }
}
