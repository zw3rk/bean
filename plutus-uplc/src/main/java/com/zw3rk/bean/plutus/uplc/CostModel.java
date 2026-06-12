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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Tracks the execution budget (ex-units) for a single UPLC evaluation.
 *
 * <p>The budget is the sum of: a one-time CEK machine startup cost; a per-step
 * machine cost for every term node computed; and, for each saturated builtin,
 * its CPU and memory cost functions evaluated on the argument sizes. The numbers
 * come from the vendored variant-E cost model (the conformance budget oracle —
 * see {@code resources/cost-model/README.md}); {@link CekMachineCosts} holds the
 * machine step costs and {@link BuiltinCostModel} the per-builtin functions.
 *
 * <p>This mirrors Plutus's CEK <em>counting</em> mode: the budget accumulates
 * with no ceiling (the conformance goldens record total spend). On-chain
 * <em>restricting</em> mode (a transaction-supplied budget that aborts on
 * exhaustion) is layered on top by the phase-2 validator.
 */
public final class CostModel {

    /** CEK machine step costs, parsed from {@code cekMachineCostsE.json}. */
    static final CekMachineCosts MACHINE = CekMachineCosts.load("/cost-model/cekMachineCostsE.json");

    /** Per-builtin CPU/memory cost functions, parsed from {@code builtinCostModelE.json}. */
    static final BuiltinCostModel BUILTINS = BuiltinCostModel.DEFAULT;

    // ── Accumulator ─────────────────────────────────────────────────────────

    private ExBudget budget = ExBudget.ZERO;

    /** Charge the one-time machine startup cost. Called once before evaluation. */
    public void chargeStartup() {
        budget = budget.add(MACHINE.startup());
    }

    /**
     * Add the CEK step cost for computing a term node. {@code Error} spends
     * nothing — the reference machine throws without charging (it is not a
     * reducible step).
     */
    public void addTermCost(UplcAst.Term term) {
        budget = budget.add(MACHINE.stepCost(term));
    }

    /** Add the cost of a saturated builtin application from its argument sizes. */
    public void addBuiltinCost(UplcAst.BuiltinFunction builtin, List<UplcAst.Const> args) {
        budget = budget.add(BUILTINS.cost(builtin, args));
    }

    /** The total accumulated execution budget so far. */
    public ExBudget total() {
        return budget;
    }

    /** Reset the budget to zero. */
    public void reset() {
        budget = ExBudget.ZERO;
    }

    // ── CEK machine step costs ────────────────────────────────────────────────

    /**
     * The constant per-step costs of the CEK machine, parsed from
     * {@code cekMachineCosts*.json}. Every reducible term node charges one of
     * these; {@code Error} charges nothing.
     */
    record CekMachineCosts(
            ExBudget startup, ExBudget var, ExBudget constant, ExBudget lambda,
            ExBudget delay, ExBudget force, ExBudget apply, ExBudget builtin,
            ExBudget constr, ExBudget casee) {

        /** The machine cost for computing a given term node. */
        ExBudget stepCost(UplcAst.Term term) {
            return switch (term) {
                case UplcAst.Term.Variable ignored -> var;
                case UplcAst.Term.Lambda ignored -> lambda;
                case UplcAst.Term.Apply ignored -> apply;
                case UplcAst.Term.Constant ignored -> constant;
                case UplcAst.Term.Builtin ignored -> builtin;
                case UplcAst.Term.Delay ignored -> delay;
                case UplcAst.Term.Force ignored -> force;
                case UplcAst.Term.Error ignored -> ExBudget.ZERO; // no spend on error
                case UplcAst.Term.Constr ignored -> constr;
                case UplcAst.Term.Case ignored -> casee;
            };
        }

        static CekMachineCosts load(String resource) {
            String json = readResource(resource);
            Map<String, Object> o = MiniJson.parseObject(json);
            return new CekMachineCosts(
                budget(o, "cekStartupCost"), budget(o, "cekVarCost"),
                budget(o, "cekConstCost"), budget(o, "cekLamCost"),
                budget(o, "cekDelayCost"), budget(o, "cekForceCost"),
                budget(o, "cekApplyCost"), budget(o, "cekBuiltinCost"),
                budget(o, "cekConstrCost"), budget(o, "cekCaseCost"));
        }

        @SuppressWarnings("unchecked")
        private static ExBudget budget(Map<String, Object> o, String key) {
            Map<String, Object> b = (Map<String, Object>) o.get(key);
            long cpu = ((Number) b.get("exBudgetCPU")).longValue();
            long mem = ((Number) b.get("exBudgetMemory")).longValue();
            return new ExBudget(cpu, mem);
        }
    }

    private static String readResource(String resource) {
        try (InputStream in = CostModel.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("cost-model resource not found: " + resource);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("failed to read cost-model resource " + resource, ex);
        }
    }
}
