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

    // ── Per-builtin operation costs (Plutus Core cost model parameters) ─────
    // Flat costs from Plutus Core specification. ProtocolParams wiring (slope +
    // intercept per argument) is future work — these are the baseline costs.

    private static final ExBudget COST_INT_ADD       = new ExBudget(85638, 100);
    private static final ExBudget COST_VERIFY_ED25519 = new ExBudget(53384111, 100);
    private static final ExBudget COST_VERIFY_ECDSA   = new ExBudget(57996947, 100);
    private static final ExBudget COST_VERIFY_SCHNORR = new ExBudget(57996947, 100);
    private static final ExBudget COST_HASH_FAST      = new ExBudget(201921, 100);
    private static final ExBudget COST_HASH_MEDIUM    = new ExBudget(806990, 100);
    private static final ExBudget COST_HASH_SLOW      = new ExBudget(1927926, 100);
    private static final ExBudget COST_SERIALISE_DATA = new ExBudget(1159724, 200);
    private static final ExBudget COST_BLS_G1_ADD     = new ExBudget(525380, 100);
    private static final ExBudget COST_BLS_G1_MUL     = new ExBudget(23228849, 100);
    private static final ExBudget COST_BLS_G2_ADD     = new ExBudget(525380, 100);
    private static final ExBudget COST_BLS_G2_MUL     = new ExBudget(23228849, 100);
    private static final ExBudget COST_PAIRING        = new ExBudget(233620349, 100);
    private static final ExBudget COST_FAST           = new ExBudget(50000, 100);
    private static final ExBudget COST_MEDIUM         = new ExBudget(200000, 100);
    private static final ExBudget COST_EXPENSIVE      = new ExBudget(1000000, 100);

    /** Look up the per-builtin cost from the Plutus Core cost model. */
    private static ExBudget costOfBuiltin(UplcAst.BuiltinFunction fn, int argCount) {
        var params = costParams(fn);
        long cpu = params.cpuSlope() * argCount + params.cpuIntercept();
        long mem = params.memSlope() * argCount + params.memIntercept();
        return new ExBudget(Math.max(cpu, 1L), Math.max(mem, 1L));
    }

    /** Cost parameters for a builtin: slope × argCount + intercept. */
    private record CostParams(long cpuSlope, long cpuIntercept, long memSlope, long memIntercept) {}

    private static CostParams costParams(UplcAst.BuiltinFunction fn) {
        return switch (fn) {
            // Crypto verify — CPU-heavy, no memory cost per arg
            case VERIFY_ED25519_SIGNATURE -> new CostParams(53384111L, 0, 1, 1);
            case VERIFY_ECDSA_SECP256K1_SIGNATURE -> new CostParams(57996947L, 0, 1, 1);
            case VERIFY_SCHNORR_SECP256K1_SIGNATURE -> new CostParams(57996947L, 0, 1, 1);
            // Hashing — moderate CPU, minor memory
            case SHA2_256 -> new CostParams(806990, 0, 1, 1);
            case SHA3_256 -> new CostParams(1927926, 0, 1, 1);
            case BLAKE2B_256, KECCAK_256, BLAKE2B_224 -> new CostParams(201921, 0, 1, 1);
            case RIPEMD_160 -> new CostParams(201921, 0, 1, 1);
            // Data serialisation — scales with data size
            case SERIALISE_DATA -> new CostParams(1159724, 0, 100, 1);
            // BLS G1 operations
            case BLS12_381_G1_ADD -> new CostParams(525380, 0, 1, 1);
            case BLS12_381_G1_SCALAR_MUL -> new CostParams(23228849L, 0, 1, 1);
            case BLS12_381_G1_NEG, BLS12_381_G1_EQUAL,
                 BLS12_381_G1_COMPRESS, BLS12_381_G1_UNCOMPRESS,
                 BLS12_381_G1_HASH_TO_GROUP -> new CostParams(52538, 0, 1, 1);
            // BLS G2 operations
            case BLS12_381_G2_ADD -> new CostParams(525380, 0, 1, 1);
            case BLS12_381_G2_SCALAR_MUL -> new CostParams(23228849L, 0, 1, 1);
            case BLS12_381_G2_NEG, BLS12_381_G2_EQUAL,
                 BLS12_381_G2_COMPRESS, BLS12_381_G2_UNCOMPRESS,
                 BLS12_381_G2_HASH_TO_GROUP -> new CostParams(52538, 0, 1, 1);
            // BLS pairing
            case BLS12_381_MILLER_LOOP -> new CostParams(233620349L, 0, 1, 1);
            case BLS12_381_MUL_ML_RESULT, BLS12_381_FINAL_VERIFY,
                 BLS12_381_G1_VERIFY_AGGREGATE, BLS12_381_G2_VERIFY_AGGREGATE,
                 BLS12_381_GG_VERIFY_AGGREGATE,
                 BLS12_381_G1_ADD_AGGREGATE, BLS12_381_G2_ADD_AGGREGATE
                 -> new CostParams(52538, 0, 1, 1);
            // V3 expensive (bitwise, expmod)
            case EXP_MOD_INTEGER,
                 AND_BYTE_STRING, OR_BYTE_STRING, XOR_BYTE_STRING,
                 COMPLEMENT_BYTE_STRING, READ_BIT, WRITE_BITS,
                 REPLICATE_BYTE, SHIFT_BYTE_STRING, ROTATE_BYTE_STRING,
                 COUNT_SET_BITS, FIND_FIRST_SET_BIT
                 -> new CostParams(1000000, 0, 100, 1);
            // Medium (bytestring, data, strings)
            case APPEND_BYTESTRING, CONS_BYTESTRING, SLICE_BYTESTRING,
                 APPEND_STRING, EQUALS_STRING, ENCODE_UTF8, DECODE_UTF8,
                 MK_PAIR_DATA, MK_NIL_DATA, MK_CONS, MK_NIL_PAIR_DATA,
                 HEAD_LIST, TAIL_LIST, NULL_LIST, CHOOSE_LIST, CHOOSE_UNIT,
                 CHOOSE_DATA, CONSTR_DATA, MAP_DATA,
                 LIST_DATA, I_DATA, B_DATA, UN_CONSTR_DATA, UN_MAP_DATA,
                 UN_LIST_DATA, UN_I_DATA, UN_B_DATA, EQUALS_DATA,
                 FST_PAIR, SND_PAIR,
                 LENGTH_OF_BYTESTRING, INDEX_BYTESTRING, EQUALS_BYTESTRING
                 -> new CostParams(200000, 0, 100, 1);
            // Fast (arithmetic)
            default -> new CostParams(50000, 0, 1, 1);
        };
    }

    /** Look up the per-builtin cost from the Plutus Core cost model. */
    private static ExBudget costOfBuiltin(UplcAst.BuiltinFunction fn) {
        return costOfBuiltin(fn, 0);
    }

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
            case UplcAst.Term.Case _     -> CASE_COST;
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
            case UplcAst.Term.Case _     -> CASE_COST;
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
        budget = budget.add(costOfBuiltin(builtin, args.size()));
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
