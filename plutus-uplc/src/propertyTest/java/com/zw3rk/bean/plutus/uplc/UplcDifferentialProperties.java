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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.lifecycle.AddLifecycleHook;
import net.jqwik.api.lifecycle.BeforeContainer;
import net.jqwik.api.lifecycle.LifecycleContext;
import net.jqwik.api.lifecycle.SkipExecutionHook;

/**
 * Property-based differential test: bean's CEK evaluator must agree with the
 * PluC reference C implementation on the <em>result</em> and the <em>execution
 * budget</em> of randomly-generated UPLC programs.
 *
 * <p>This is the strongest oracle for inputs no fixed corpus covers — it is how
 * we would catch the next stale-snapshot class of divergence automatically.
 * Programs are generated over a deliberately <b>safe subset</b>: closed terms
 * built from integer/bool constants, lambda/apply, force/delay, integer
 * arithmetic ({@code add/subtract/multiplyInteger}), integer comparison
 * ({@code lessThan/lessThanEquals/equalsInteger}) and {@code ifThenElse}. These
 * builtins have an identical cost model in PluC's snapshot and in variant E, so
 * the budget — not just the result — must match to the ex-unit. Every program is
 * total (type-correct, no error), so both evaluators succeed.
 *
 * <p>Opt-in (run via {@code make pluc-diff}, i.e. {@code -Dpluc.differential=true})
 * and gated on the PluC binary — {@link DifferentialOptIn} <b>skips</b> the
 * property cleanly when either is absent. (A jqwik {@code @Property} cannot gate
 * itself with {@code assumeTrue}: in the body that rejects every try — reported
 * as {@code "exhausted after N tries and N rejections"} — and in a
 * {@code @BeforeProperty} hook a {@code TestAbortedException} surfaces as a
 * failure. A {@link SkipExecutionHook} is the only clean skip.)
 */
@AddLifecycleHook(UplcDifferentialProperties.DifferentialOptIn.class)
class UplcDifferentialProperties {

    /** Skip (not fail) the differential unless opted in and PluC is present. */
    static final class DifferentialOptIn implements SkipExecutionHook {
        @Override
        public SkipResult shouldBeSkipped(LifecycleContext context) {
            if (!Boolean.getBoolean("pluc.differential")) {
                return SkipResult.skip(
                    "differential tests are opt-in — run `make pluc-diff` (-Dpluc.differential=true)");
            }
            if (PluC.resolve() == null) {
                return SkipResult.skip("PluC binary not found");
            }
            return SkipResult.doNotSkip();
        }
    }

    private static Path pluc;

    @BeforeContainer
    static void locate() {
        pluc = PluC.resolve();
    }

    private static final Pattern RESULT_INT =
        Pattern.compile("con\\s+integer\\s+(-?\\d+)");

    @Property(tries = 250)
    void beanAndPluCAgreeOnResultAndBudget(@ForAll long seed) {
        String program = new Gen(new Random(seed)).program();

        // bean: a total integer program always succeeds with an integer result.
        UplcAst.Program p = UplcParser.toDeBruijn(UplcParser.parse(program));
        CekMachine.EvalResult r = CekMachine.evaluateWithBudget(p.term());
        BigInteger beanVal = switch (r.value()) {
            case CekMachine.CekValue.Con(UplcAst.Const.IntegerValue(var n)) -> n;
            default -> throw new AssertionError("expected an integer result for: " + program);
        };

        PluC.Result pr = PluC.run(pluc, program);
        assumeTrue(!pr.failed(), "PluC failed unexpectedly (skipping): " + program);

        Matcher m = RESULT_INT.matcher(pr.result());
        assertEquals(true, m.find(), "no integer in PluC result for: " + program);
        BigInteger plucVal = new BigInteger(m.group(1));

        assertEquals(plucVal, beanVal, "result mismatch (seed=" + seed + "): " + program);
        assertEquals(pr.cpu(), r.budget().cpu(), "CPU budget mismatch (seed=" + seed + "): " + program);
        assertEquals(pr.mem(), r.budget().memory(), "mem budget mismatch (seed=" + seed + "): " + program);
    }

    /**
     * A generator of closed, total, integer-valued UPLC programs over the safe
     * subset. Variables are named {@code v0, v1, …} by binding depth, so each
     * referenced variable is bound by a unique enclosing {@code lam} (the term is
     * always closed). All operations are total, so evaluation never errors.
     */
    private static final class Gen {
        private final Random r;
        private static final int MAX_DEPTH = 4;
        private static final String[] ARITH = {"addInteger", "subtractInteger", "multiplyInteger"};
        private static final String[] CMP = {"lessThanInteger", "lessThanEqualsInteger", "equalsInteger"};

        Gen(Random r) {
            this.r = r;
        }

        String program() {
            return "(program 1.0.0 " + intExpr(MAX_DEPTH, 0) + ")";
        }

        /** An integer-valued expression; {@code scope} = number of in-scope int vars. */
        private String intExpr(int depth, int scope) {
            int choice = depth <= 0 ? r.nextInt(2) : r.nextInt(6);
            return switch (choice) {
                case 0 -> "(con integer " + (r.nextInt(19) - 9) + ")";
                case 1 -> scope > 0 ? "v" + r.nextInt(scope) : "(con integer " + (r.nextInt(19) - 9) + ")";
                case 2, 3 -> { // binary arithmetic
                    String op = ARITH[r.nextInt(ARITH.length)];
                    yield "[ [ (builtin " + op + ") " + intExpr(depth - 1, scope) + " ] "
                        + intExpr(depth - 1, scope) + " ]";
                }
                case 4 -> // ifThenElse (strict: both branches evaluated)
                    "[ [ [ (force (builtin ifThenElse)) " + boolExpr(depth - 1, scope) + " ] "
                        + intExpr(depth - 1, scope) + " ] " + intExpr(depth - 1, scope) + " ]";
                default -> // let-binding via lambda application
                    "[ (lam v" + scope + " " + intExpr(depth - 1, scope + 1) + ") "
                        + intExpr(depth - 1, scope) + " ]";
            };
        }

        private String boolExpr(int depth, int scope) {
            if (depth <= 0 && r.nextBoolean()) {
                return "(con bool " + (r.nextBoolean() ? "True" : "False") + ")";
            }
            String op = CMP[r.nextInt(CMP.length)];
            return "[ [ (builtin " + op + ") " + intExpr(depth - 1, scope) + " ] "
                + intExpr(depth - 1, scope) + " ]";
        }
    }
}
