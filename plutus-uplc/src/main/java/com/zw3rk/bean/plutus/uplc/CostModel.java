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

import java.util.List;

/**
 * A cost model that tracks execution units (ex-units) for UPLC evaluation.
 *
 * <p>Each CEK machine step (term node processed) and each builtin call
 * incurs CPU and memory costs. The model accumulates these into an
 * {@link ExBudget} that can be queried via {@link #total()}.
 *
 * <p>AST node costs follow the Plutus Core CEK cost specification
 * (constant per-step costs). Builtin costs are currently a flat default;
 * per-builtin cost models from protocol parameters will be added in a
 * subsequent step.
 */
public final class CostModel {

    // ── AST node costs (per the Plutus Core CEK spec) ──────────────────────

    private static final ExBudget VAR_COST      = new ExBudget(1000, 100);
    private static final ExBudget LAMBDA_COST    = new ExBudget(1000, 100);
    private static final ExBudget APPLY_COST     = new ExBudget(1000, 100);
    private static final ExBudget CONSTANT_COST  = new ExBudget(1000, 100);
    private static final ExBudget BUILTIN_COST   = new ExBudget(1000, 100);
    private static final ExBudget DELAY_COST     = new ExBudget(1000, 100);
    private static final ExBudget FORCE_COST     = new ExBudget(1000, 100);
    private static final ExBudget ERROR_COST     = new ExBudget(1000, 100);
    private static final ExBudget CONSTR_COST    = new ExBudget(1000, 100);
    private static final ExBudget CASE_COST      = new ExBudget(1000, 100);

    // ── Default builtin cost (placeholder until M5.3 proper cost models) ───
    // TODO: Wire per-builtin cost models from protocol parameters (M5.3).
    private static final ExBudget DEFAULT_BUILTIN_OP_COST =
        new ExBudget(10000, 100);

    // ── Accumulator ─────────────────────────────────────────────────────────

    private ExBudget budget = ExBudget.ZERO;

    /**
     * Add the CEK step cost for processing a term node.
     * Called by the evaluator for every term it encounters in
     * {@link CekState.Computing}.
     */
    public void addTermCost(UplcAst.Term term) {
        ExBudget cost = switch (term) {
            case UplcAst.Term.Variable _ -> VAR_COST;
            case UplcAst.Term.Lambda _   -> LAMBDA_COST;
            case UplcAst.Term.Apply _    -> APPLY_COST;
            case UplcAst.Term.Constant _ -> CONSTANT_COST;
            case UplcAst.Term.Builtin _  -> BUILTIN_COST;
            case UplcAst.Term.Delay _    -> DELAY_COST;
            case UplcAst.Term.Force _    -> FORCE_COST;
            case UplcAst.Term.Error _    -> ERROR_COST;
            case UplcAst.Term.Constr _   -> CONSTR_COST;
        };
        budget = budget.add(cost);
    }

    /** Add the CEK step cost, exposing the cost being added (for tests). */
    public ExBudget addTermCostReturning(UplcAst.Term term) {
        ExBudget cost = costOfTerm(term);
        budget = budget.add(cost);
        return cost;
    }

    /** Return the cost that would be added without modifying state. */
    public static ExBudget costOfTerm(UplcAst.Term term) {
        return switch (term) {
            case UplcAst.Term.Variable _ -> VAR_COST;
            case UplcAst.Term.Lambda _   -> LAMBDA_COST;
            case UplcAst.Term.Apply _    -> APPLY_COST;
            case UplcAst.Term.Constant _ -> CONSTANT_COST;
            case UplcAst.Term.Builtin _  -> BUILTIN_COST;
            case UplcAst.Term.Delay _    -> DELAY_COST;
            case UplcAst.Term.Force _    -> FORCE_COST;
            case UplcAst.Term.Error _    -> ERROR_COST;
            case UplcAst.Term.Constr _   -> CONSTR_COST;
        };
    }

    /**
     * Add the cost of evaluating a saturated builtin call.
     * For now uses a flat default; per-builtin cost models based on
     * protocol parameters will be wired in M5.3.
     */
    public void addBuiltinCost(
            UplcAst.BuiltinFunction builtin,
            List<UplcAst.Const> args) {
        budget = budget.add(DEFAULT_BUILTIN_OP_COST);
    }

    /** The total accumulated execution budget so far. */
    public ExBudget total() {
        return budget;
    }

    /** Reset the budget to zero. */
    public void reset() {
        budget = ExBudget.ZERO;
    }
}
