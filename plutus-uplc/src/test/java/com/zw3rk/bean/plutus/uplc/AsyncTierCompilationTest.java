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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Async behaviour of the Plutus evaluation tiers: the first hot use ({@link
 * CompiledProgram#COMPILE_AFTER_USES} for L2b, the second use for L2a) never blocks the caller — it
 * enqueues a bounded daemon build and falls back to the deterministic L1 CEK — and {@link
 * CompiledProgram#awaitPendingForTest(long)} / {@link PrefixTemplate#awaitPendingForTest(long)}
 * drain the queues, after which the compiled tier serves identical verdicts and budgets.
 */
@DisplayName("Async tier compilation")
final class AsyncTierCompilationTest {

  private static final CekMachine.MachineParameters PARAMS =
      new CekMachine.MachineParameters(PlutusRules.DIJKSTRA_1_71, 12, UplcAst.Version.V1_1_0);

  private static final CostModelFromFlat.CostModelTemplate VARIANT =
      CostModelFromFlat.CostModelTemplate.VARIANT_E;

  private static final ExBudget RECORD_CEILING = new ExBudget(10_000_000_000L, 14_000_000L);

  private static final int LOG_CAP = 1_000_000;

  @AfterEach
  void restoreFlags() {
    System.clearProperty(CompiledProgram.ENABLE_PROPERTY);
    System.clearProperty(CompiledRegion.ENABLE_PROPERTY);
  }

  private static void enableTiers() {
    System.setProperty(CompiledProgram.ENABLE_PROPERTY, "true");
    System.setProperty(CompiledRegion.ENABLE_PROPERTY, "true");
  }

  // ── fixtures ────────────────────────────────────────────────────────────

  private static UplcAst.Term parseValidator(String body) {
    return UplcParser.toDeBruijn(UplcParser.parse("(program 1.1.0 " + body + ")")).term();
  }

  private static UplcAst.Term addValidator() {
    return parseValidator(
        "(lam ctx [[(builtin addInteger) (con integer 40)] (con integer 2)])");
  }

  private static UplcAst.Term ifElseValidator() {
    UplcAst.Term cond =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Force(
                new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.IF_THEN_ELSE.index())),
            new UplcAst.Term.Constant(new UplcAst.Const.BoolValue(true)));
    UplcAst.Term applied =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(
                cond,
                new UplcAst.Term.Delay(
                    new UplcAst.Term.Constant(
                        new UplcAst.Const.IntegerValue(BigInteger.ONE)))),
            new UplcAst.Term.Delay(
                new UplcAst.Term.Constant(
                    new UplcAst.Const.IntegerValue(BigInteger.TWO))));
    UplcAst.Term forced = new UplcAst.Term.Force(applied);
    return new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), forced);
  }

  private static PlutusProgramCache.Decoded anchorFor(byte[] flat, UplcAst.Term validator) {
    return new PlutusProgramCache.Decoded(
        flat, new UplcAst.Program(UplcAst.Version.V1_1_0, validator));
  }

  private static UplcAst.Term appliedOf(UplcAst.Term validator, List<UplcAst.Const> args) {
    UplcAst.Term term = validator;
    for (UplcAst.Const arg : args) {
      term = new UplcAst.Term.Apply(term, new UplcAst.Term.Constant(arg));
    }
    return term;
  }

  private static UplcAst.Term[] argTermsOf(List<UplcAst.Const> args) {
    UplcAst.Term[] terms = new UplcAst.Term[args.size()];
    for (int i = 0; i < terms.length; i++) {
      terms[i] = new UplcAst.Term.Constant(args.get(i));
    }
    return terms;
  }

  // ── outcome capture ─────────────────────────────────────────────────────

  private record Probe(boolean ok, String canon, String failure, ExBudget spent) {}

  private static String canon(CekMachine.CekValue value) {
    return value.getClass().getName() + ":" + value;
  }

  private static String failureOf(RuntimeException e) {
    return e.getClass().getName() + ": " + e.getMessage();
  }

  private static Probe runBaseline(UplcAst.Term applied, ExBudget ceiling) {
    CostModel cost = new CostModel(ceiling);
    try {
      CekMachine.EvalResult result = CekMachine.evaluateWithinBudget(applied, cost, PARAMS);
      return new Probe(true, canon(result.value()), null, cost.total());
    } catch (RuntimeException e) {
      return new Probe(false, null, failureOf(e), cost.total());
    }
  }

  private static Probe runCompiled(
      CompiledProgram program, List<UplcAst.Const> args, ExBudget ceiling) {
    CostModel cost = new CostModel(ceiling);
    try {
      CekMachine.CekValue value = CompiledCek.runApplied(program, args, cost, PARAMS);
      return new Probe(true, canon(value), null, cost.total());
    } catch (RuntimeException e) {
      return new Probe(false, null, failureOf(e), cost.total());
    }
  }

  private static Probe runPrefix(
      PrefixTemplate template, List<UplcAst.Const> args, ExBudget ceiling) {
    CostModel cost = new CostModel(ceiling);
    try {
      cost.chargePrefix(template, args.size());
      CekMachine.CekValue value =
          CekMachine.evaluateApplied(template.value(), argTermsOf(args), cost, PARAMS);
      return new Probe(true, canon(value), null, cost.total());
    } catch (RuntimeException e) {
      return new Probe(false, null, failureOf(e), cost.total());
    }
  }

  private static PrefixTemplate prefixAfterAsync(
      PlutusProgramCache.Decoded anchor, List<UplcAst.Const> args) {
    CostModel counting = new CostModel();
    PrefixTemplate template =
        PrefixTemplate.forUses(anchor, 2, VARIANT, PARAMS, counting, RECORD_CEILING, LOG_CAP);
    if (template == null) {
      awaitPrefix();
      template =
          PrefixTemplate.forUses(anchor, 2, VARIANT, PARAMS, counting, RECORD_CEILING, LOG_CAP);
    }
    return template;
  }

  private static void awaitCompiled() {
    try {
      CompiledProgram.awaitPendingForTest(5_000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static void awaitPrefix() {
    try {
      PrefixTemplate.awaitPendingForTest(5_000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static void assertProbeEquals(String context, Probe expected, Probe actual) {
    assertEquals(expected.ok(), actual.ok(), context + " success; failure=" + actual.failure());
    assertEquals(expected.canon(), actual.canon(), context + " value; failure=" + actual.failure());
    assertEquals(expected.failure(), actual.failure(), context + " failure");
    assertEquals(
        expected.spent(),
        actual.spent(),
        context + " spent; ok=" + actual.ok() + " failure=" + actual.failure());
  }

  // ── async behaviour ─────────────────────────────────────────────────────

  /**
   * The first call at the compilation threshold enqueues the build and returns {@code null} (the
   * caller falls back to L1 without blocking); after the drain the compiled tier is installed and
   * served, and agrees with the baseline.
   */
  @Test
  void firstUseAtThresholdFallsBackAndAsyncBuildServesCompiledTier() {
    enableTiers();
    UplcAst.Term validator = addValidator();
    List<UplcAst.Const> args = List.of(new UplcAst.Const.UnitValue());
    PlutusProgramCache.Decoded anchor =
        anchorFor(new byte[] {(byte) 0xC0, 0x01}, validator);

    assertNull(
        CompiledProgram.forUses(anchor, CompiledProgram.COMPILE_AFTER_USES),
        "first hot use must not block on compilation");
    assertNull(anchor.ir(), "nothing installed before the drain");

    awaitCompiled();

    CompiledProgram served =
        CompiledProgram.forUses(anchor, CompiledProgram.COMPILE_AFTER_USES + 1);
    assertNotNull(served, "compiled tier must be served after the drain");
    assertSame(anchor.ir(), served, "the installed winner serves every later use");

    Probe base = runBaseline(appliedOf(validator, args), null);
    assertTrue(base.ok(), "baseline must succeed: " + base.failure());
    assertProbeEquals("compiled after await", base, runCompiled(served, args, null));
  }

  /**
   * Concurrent hot calls to both async builders neither throw nor leak in-flight work, and every
   * thread observes the same verdict and CPU/memory budgets as the L1 CEK.
   */
  @Test
  void concurrentHotCallsAgreeWithBaselineAndLeaveNoPendingWork() throws Exception {
    enableTiers();
    UplcAst.Term validator = ifElseValidator();
    List<UplcAst.Const> args = List.of(new UplcAst.Const.UnitValue());
    UplcAst.Term applied = appliedOf(validator, args);
    PlutusProgramCache.Decoded anchor =
        anchorFor(new byte[] {(byte) 0xC0, 0x02}, validator);

    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      CountDownLatch gate = new CountDownLatch(1);
      List<Future<Void>> futures = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        futures.add(
            pool.submit(
                () -> {
                  gate.await(30, TimeUnit.SECONDS);
                  CompiledProgram.forUses(anchor, CompiledProgram.COMPILE_AFTER_USES);
                  PrefixTemplate.forUses(
                      anchor, 2, VARIANT, PARAMS, new CostModel(), RECORD_CEILING, LOG_CAP);
                  CompiledProgram mine = CompiledProgram.compile(validator);
                  assertProbeEquals(
                      "thread compiled vs L1",
                      runBaseline(applied, null),
                      runCompiled(mine, args, null));
                  return null;
                }));
      }
      gate.countDown();
      for (Future<Void> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    awaitCompiled();
    awaitPrefix();
    assertNotNull(anchor.ir(), "the racy builds install exactly one winner (no leaked entry)");
    CompiledProgram served =
        CompiledProgram.forUses(anchor, CompiledProgram.COMPILE_AFTER_USES + 1);
    assertNotNull(served, "compiled tier served after concurrent use");
    PrefixTemplate template = prefixAfterAsync(anchor, args);
    assertNotNull(template, "prefix template served after concurrent use");
    Probe base = runBaseline(applied, null);
    assertTrue(base.ok(), "baseline must succeed: " + base.failure());
    assertProbeEquals("compiled after concurrent use", base, runCompiled(served, args, null));
    assertProbeEquals("prefix after concurrent use", base, runPrefix(template, args, null));
  }

  /**
   * A budget-edge script (fails by one CPU step) reports the identical failure verdict and
   * consumed budget on L1 and on the compiled tier, both before the async build (direct compile)
   * and after it is installed.
   */
  @Test
  void budgetEdgeFailureMatchesBeforeAndAfterAsyncCompilation() {
    enableTiers();
    UplcAst.Term validator = addValidator();
    List<UplcAst.Const> args = List.of(new UplcAst.Const.UnitValue());
    UplcAst.Term applied = appliedOf(validator, args);

    Probe exact = runBaseline(applied, null);
    assertTrue(exact.ok(), "script must succeed unbounded: " + exact.failure());
    assertTrue(exact.spent().cpu() > 0, "needs a nonzero CPU spend to shave one step off");
    ExBudget edge = new ExBudget(exact.spent().cpu() - 1, exact.spent().memory());

    Probe baseEdge = runBaseline(applied, edge);
    assertFalse(baseEdge.ok(), "one CPU step less must exhaust the budget");
    assertTrue(
        baseEdge.failure().contains("BudgetExhausted"), "must be budget exhaustion: " + baseEdge);

    assertProbeEquals(
        "direct compiled at the edge",
        baseEdge,
        runCompiled(CompiledProgram.compile(validator), args, edge));

    PlutusProgramCache.Decoded anchor =
        anchorFor(new byte[] {(byte) 0xC0, 0x03}, validator);
    assertNull(CompiledProgram.forUses(anchor, CompiledProgram.COMPILE_AFTER_USES));
    awaitCompiled();
    CompiledProgram served =
        CompiledProgram.forUses(anchor, CompiledProgram.COMPILE_AFTER_USES + 1);
    assertNotNull(served, "compiled tier must be served after the drain");
    assertProbeEquals("async compiled at the edge", baseEdge, runCompiled(served, args, edge));
  }
}
