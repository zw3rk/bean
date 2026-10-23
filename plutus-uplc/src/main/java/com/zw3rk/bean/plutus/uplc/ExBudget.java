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

/**
 * Execution budget — the amount of CPU and memory used during evaluation.
 *
 * <p>This mirrors Plutus Core's {@code ExBudget} type. CPU is measured
 * in abstract "ex-unit" steps, memory in abstract "ex-unit" bytes.
 */
public record ExBudget(long cpu, long memory) {

    /** Zero budget — the identity for addition. */
    public static final ExBudget ZERO = new ExBudget(0, 0);

    /** Add two budgets together, saturating at {@link Long#MAX_VALUE}. */
    public ExBudget add(ExBudget other) {
        long newCpu = addSaturating(cpu, other.cpu);
        long newMem = addSaturating(memory, other.memory);
        return new ExBudget(newCpu, newMem);
    }

    /**
     * Saturating addition, delegating to {@link CostingFun#satAdd} (Plutus
     * {@code SatInt}): a negative overflow clamps at {@code -Long.MAX_VALUE},
     * not {@code +Long.MAX_VALUE}.
     */
    private static long addSaturating(long a, long b) {
        return CostingFun.satAdd(a, b);
    }
}
