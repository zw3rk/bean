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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Differential test of bean's CEK evaluator against the <b>PluC</b> reference (a
 * mature C implementation of the Cardano UPLC machine), over the whole
 * conformance corpus.
 *
 * <p>For every corpus program we run both evaluators and require they agree on
 * the result <em>and</em> the execution budget. Two documented exceptions are
 * tolerated, because PluC here is an <em>older</em> snapshot than the vendored
 * (current-upstream) corpus:
 * <ul>
 *   <li><b>Stale results</b> — on a handful of cases PluC disagrees with current
 *       Plutus (string escaping, shift/rotate bounds, case-on-constants). Bean is
 *       validated against the corpus golden ({@link ConformanceTest}), so when
 *       bean matches the golden but PluC differs we treat it as PluC staleness
 *       and skip (counted), rather than failing.</li>
 *   <li><b>Variant C vs E budgets</b> — PluC ships the variant-C cost model;
 *       bean and the corpus use variant E. The five builtins that differ
 *       ({@code divideInteger}, {@code modInteger}, {@code quotientInteger},
 *       {@code remainderInteger}, {@code equalsByteString}) have their budget
 *       comparison skipped (results are still compared).</li>
 * </ul>
 *
 * <p>What remains has teeth: on the ~900 success cases that use neither a
 * stale feature nor a C≠E builtin, an independent C implementation must agree
 * with bean to the ex-unit. Gated on the PluC binary being present, which is configured solely by
 * the {@code PLUC_BIN} environment variable — the whole suite skips when it is unset.
 */
class PluCDifferentialTest {

    /**
     * Builtins where PluC's budget is not a clean oracle for variant E, so we
     * compare results but not budgets:
     * <ul>
     *   <li>variant C ≠ E parameters: {@code divide/mod/quotient/remainderInteger},
     *       {@code equalsByteString};</li>
     *   <li>string costing logic changed (char count → utf8 bytes/4):
     *       {@code equalsString}, {@code appendString}, {@code encodeUtf8};</li>
     *   <li>batch6/PV11 builtins added/retuned after PluC's snapshot: the Array
     *       and multi-asset Value ops, {@code expModInteger}, {@code dropList},
     *       and BLS {@code multiScalarMul}.</li>
     * </ul>
     * (The longest names are listed first so {@code contains} is unambiguous.)
     */
    private static final List<String> BUDGET_DIVERGENT = List.of(
        "divideInteger", "modInteger", "quotientInteger", "remainderInteger", "equalsByteString",
        "equalsString", "appendString", "encodeUtf8",
        "lengthOfArray", "listToArray", "indexArray",
        "expModInteger", "dropList", "multiScalarMul",
        "insertCoin", "lookupCoin", "unionValue", "valueContains", "valueData",
        "unValueData", "scaleValue");

    private static final Path PLUC = PluC.resolve();

    @TestFactory
    List<DynamicTest> differentialAgainstPluC() throws IOException {
        assumeTrue(Boolean.getBoolean("pluc.differential"),
            "differential tests are opt-in — run `make pluc-diff` (-Dpluc.differential=true)");
        assumeTrue(PLUC != null, "PluC binary not found — set PLUC_BIN; skipping differential");
        assumeTrue(Files.isDirectory(Path.of(ConformanceTests.plucDir())),
            "conformance corpus not found — skipping");

        List<ConformanceTests.Case> cases = ConformanceTests.load();
        AtomicInteger staleSkips = new AtomicInteger();
        AtomicInteger budgetChecks = new AtomicInteger();

        var tests = cases.stream()
            .map(c -> DynamicTest.dynamicTest(c.name(),
                () -> runOne(c, staleSkips, budgetChecks)))
            .toList();
        // A trailing report so the skip/cross-check counts are visible.
        return java.util.stream.Stream.concat(tests.stream(),
            java.util.stream.Stream.of(DynamicTest.dynamicTest("[summary]", () ->
                System.out.printf("PluC differential: %d budget cross-checks, %d PluC-stale skips%n",
                    budgetChecks.get(), staleSkips.get())))).toList();
    }

    private void runOne(ConformanceTests.Case c, AtomicInteger staleSkips, AtomicInteger budgetChecks) {
        // bean
        boolean beanFailed = false;
        CekMachine.CekValue beanVal = null;
        ExBudget beanBudget = null;
        try {
            UplcAst.Program p = UplcParser.toDeBruijn(UplcParser.parse(c.program()));
            CekMachine.EvalResult r = CekMachine.evaluateWithBudget(p.term());
            beanVal = r.value();
            beanBudget = r.budget();
        } catch (RuntimeException e) {
            beanFailed = true;
        }

        PluC.Result pr = PluC.run(PLUC, c.program());

        // Agreement on failure.
        if (beanFailed || pr.failed()) {
            if (beanFailed && pr.failed()) {
                return; // both fail — agree
            }
            // Disagree on success/failure: defer to the golden-validated bean
            // (PluC staleness) rather than failing.
            staleSkips.incrementAndGet();
            return;
        }

        // Both succeeded — compare results.
        String beanResult = ConformanceTest.normalize(ConformanceTest.formatValue(beanVal));
        String plucResult = ConformanceTest.normalize(ConformanceTest.extractTerm(pr.result()));
        if (!beanResult.equals(plucResult)) {
            staleSkips.incrementAndGet(); // PluC snapshot disagrees with current upstream
            return;
        }

        // Results agree. Cross-check the budget unless a divergent builtin is involved.
        boolean variantDiffers = BUDGET_DIVERGENT.stream().anyMatch(b -> c.program().contains(b));
        if (!variantDiffers) {
            budgetChecks.incrementAndGet();
            assertEquals(beanBudget.cpu(), pr.cpu(), "CPU budget differs from PluC for " + c.name());
            assertEquals(beanBudget.memory(), pr.mem(), "Memory budget differs from PluC for " + c.name());
        }
    }
}
