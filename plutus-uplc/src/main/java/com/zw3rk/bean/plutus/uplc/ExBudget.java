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
     * The difference {@code this - other} per dimension (may be negative). Used only to accumulate a
     * signed shadow delta (NDC-1 count mode); saturates at the {@code long} bounds.
     */
    public ExBudget subtract(ExBudget other) {
        return new ExBudget(subSaturating(cpu, other.cpu), subSaturating(memory, other.memory));
    }

    private static long subSaturating(long a, long b) {
        long diff = a - b;
        // Overflow iff the operands have different signs and the result sign differs from a's.
        if (((a ^ b) & (a ^ diff)) < 0) {
            return a < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
        return diff;
    }

    private static long addSaturating(long a, long b) {
        long sum = a + b;
        // If signs match but result sign differs → overflow
        if (((a ^ sum) & (b ^ sum)) < 0) {
            return Long.MAX_VALUE;
        }
        return sum;
    }
}
