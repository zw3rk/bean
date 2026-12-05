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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BytesKey;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Differential parity across the Plutus evaluation tiers (L1 program cache, L2a prefix template,
 * L2b compiled program, L3 JIT region) against the {@link CekMachine} baseline.
 *
 * <p>Every fixture is run through each tier in both counting and restricting mode and must agree
 * exactly: the value (class and content), the final budget, and — on failure — the exception class,
 * message and spent budget.
 */
@DisplayName("Plutus evaluation tier parity")
class TierParityTest {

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

  // ── fixtures ────────────────────────────────────────────────────────────

  /** One closed validator plus the constant arguments it is applied to. */
  private record Fixture(String name, UplcAst.Term validator, List<UplcAst.Const> args) {}

  private static UplcAst.Term parseValidator(String body) {
    return UplcParser.toDeBruijn(UplcParser.parse("(program 1.1.0 " + body + ")")).term();
  }

  private static UplcAst.Const unit() {
    return new UplcAst.Const.UnitValue();
  }

  private static UplcAst.Const intConst(long v) {
    return new UplcAst.Const.IntegerValue(BigInteger.valueOf(v));
  }

  /** Validators covering every tier-relevant shape: closures, builtins, errors, data. */
  private static List<Fixture> fixtures() {
    List<Fixture> out = new ArrayList<>();
    out.add(new Fixture("unit1", parseValidator("(lam ctx (con unit ()))"), List.of(unit())));
    out.add(
        new Fixture(
            "unit3",
            parseValidator("(lam d (lam r (lam ctx (con unit ()))))"),
            List.of(unit(), unit(), unit())));
    out.add(
        new Fixture(
            "addInteger",
            parseValidator("(lam ctx [[(builtin addInteger) (con integer 40)] (con integer 2)])"),
            List.of(unit())));
    out.add(
        new Fixture(
            "delayForce",
            parseValidator("(lam ctx (force (delay (con integer 7))))"),
            List.of(unit())));
    out.add(new Fixture("error", parseValidator("(lam ctx (error))"), List.of(unit())));
    out.add(
        new Fixture(
            "divZero",
            parseValidator("(lam ctx [[(builtin divideInteger) (con integer 1)] (con integer 0)])"),
            List.of(unit())));
    out.add(
        new Fixture(
            "closureResult", parseValidator("(lam ctx (lam x x))"), List.of(unit(), intConst(9))));
    out.add(new Fixture("singleClosure", parseValidator("(lam ctx (lam x x))"), List.of(unit())));
    out.add(new Fixture("ifThenElse", ifElseValidator(), List.of(unit())));
    out.add(new Fixture("caseConstr", caseValidator(), List.of(unit())));
    return out;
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
                cond, new UplcAst.Term.Delay(new UplcAst.Term.Constant(intConst(1)))),
            new UplcAst.Term.Delay(new UplcAst.Term.Constant(intConst(2))));
    UplcAst.Term forced = new UplcAst.Term.Force(applied);
    return new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), forced);
  }

  private static UplcAst.Term caseValidator() {
    UplcAst.Term scrutinee =
        new UplcAst.Term.Constr(BigInteger.ONE, List.of(new UplcAst.Term.Constant(intConst(42))));
    UplcAst.Term.Branch branch =
        new UplcAst.Term.Branch(
            1L,
            List.of(),
            new UplcAst.Term.Lambda(
                UplcAst.Name.deBruijn(0), new UplcAst.Term.Variable(UplcAst.Name.deBruijn(1))));
    UplcAst.Term body = new UplcAst.Term.Case(scrutinee, List.of(branch));
    return new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), body);
  }

  private static UplcAst.Term appliedOf(Fixture f) {
    UplcAst.Term term = f.validator();
    for (UplcAst.Const arg : f.args()) {
      term = new UplcAst.Term.Apply(term, new UplcAst.Term.Constant(arg));
    }
    return term;
  }

  private static UplcAst.Term[] argTermsOf(Fixture f) {
    UplcAst.Term[] terms = new UplcAst.Term[f.args().size()];
    for (int i = 0; i < terms.length; i++) {
      terms[i] = new UplcAst.Term.Constant(f.args().get(i));
    }
    return terms;
  }

  // ── outcome capture ─────────────────────────────────────────────────────

  private record Probe(boolean ok, String canon, String failure, ExBudget spent) {}

  /** Canonical value rendering: both closure shapes map to one class so tiers compare. */
  static String canon(CekMachine.CekValue value) {
    return switch (value) {
      case CekMachine.CekValue.Con(var c) -> "Con(" + c + ")";
      case CekMachine.CekValue.Delayed(var body, var env, var fromDelay) ->
          "Closure(delay=" + fromDelay + ",body=" + body + ",env=" + envText(env) + ")";
      case CekMachine.CekValue.NodeClosure(var body, var env, var fromDelay) ->
          "Closure(delay=" + fromDelay + ",body=" + nodeText(body) + ",env=" + envText(env) + ")";
      case CekMachine.CekValue.BuiltinApp(var fn, var args, var forces) ->
          "BuiltinApp(" + fn + ",forces=" + forces + ",args=" + args.size() + ")";
      case CekMachine.CekValue.ConstrApp(var tag, var args) ->
          "ConstrApp(" + tag + ",fields=" + args.size() + ")";
    };
  }

  private static String envText(CekMachine.CekEnvironment env) {
    if (env == null) {
      return "empty";
    }
    List<String> heads = new ArrayList<>();
    CekMachine.CekEnvironment cur = env;
    for (int i = 0; i < 4 && cur != null; i++) {
      heads.add(shortValue(cur.head()));
      cur = cur.tail();
    }
    return "depth[" + String.join(",", heads) + (cur == null ? "]" : ",..]");
  }

  private static String shortValue(CekMachine.CekValue value) {
    return switch (value) {
      case CekMachine.CekValue.Con(var c) -> "Con(" + c + ")";
      case CekMachine.CekValue.Delayed(var body, var env, var fromDelay) ->
          "Closure(delay=" + fromDelay + ")";
      case CekMachine.CekValue.NodeClosure(var body, var env, var fromDelay) ->
          "NodeClosure(delay=" + fromDelay + ",op=" + body.op + ")";
      case CekMachine.CekValue.BuiltinApp(var fn, var args, var forces) -> "BuiltinApp(" + fn + ")";
      case CekMachine.CekValue.ConstrApp(var tag, var args) -> "ConstrApp(" + tag + ")";
    };
  }

  private static String nodeText(CompiledProgram.Node node) {
    StringBuilder sb = new StringBuilder();
    nodeTextInto(node, sb, 6);
    return sb.toString();
  }

  // ── tier runners ────────────────────────────────────────────────────────

  private static Probe runBaseline(UplcAst.Term applied, ExBudget ceiling) {
    CostModel cost = new CostModel(ceiling);
    try {
      CekMachine.EvalResult result = CekMachine.evaluateWithinBudget(applied, cost, PARAMS);
      return new Probe(true, canon(result.value()), null, cost.total());
    } catch (RuntimeException e) {
      return new Probe(false, null, failureOf(e), cost.total());
    }
  }

  private static Probe runBaselineCounted(UplcAst.Term applied) {
    return runBaseline(applied, null);
  }

  private static String failureOf(RuntimeException e) {
    return e.getClass().getName() + ": " + e.getMessage();
  }

  private static PlutusProgramCache.Decoded anchorFor(Fixture f, byte[] flat) {
    return new PlutusProgramCache.Decoded(
        flat, new UplcAst.Program(UplcAst.Version.V1_1_0, f.validator()));
  }

  private static PrefixTemplate prefixAfterAsync(
      PlutusProgramCache.Decoded anchor, CostModel counting) {
    PrefixTemplate t =
        PrefixTemplate.forUses(anchor, 2, VARIANT, PARAMS, counting, RECORD_CEILING, LOG_CAP);
    if (t == null) {
      try {
        PrefixTemplate.awaitPendingForTest(5_000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError(e);
      }
      t = PrefixTemplate.forUses(anchor, 2, VARIANT, PARAMS, counting, RECORD_CEILING, LOG_CAP);
    }
    return t;
  }

  private static Probe runPrefix(Fixture f, PlutusProgramCache.Decoded anchor, ExBudget ceiling) {
    CostModel counting = new CostModel();
    PrefixTemplate template = prefixAfterAsync(anchor, counting);
    assertNotNull(template, "prefix template must build for " + f.name());
    CostModel cost = new CostModel(ceiling);
    try {
      cost.chargePrefix(template, f.args().size());
      CekMachine.CekValue fun =
          CekMachine.evaluateApplied(template.value(), argTermsOf(f), cost, PARAMS);
      return new Probe(true, canon(fun), null, cost.total());
    } catch (RuntimeException e) {
      return new Probe(false, null, failureOf(e), cost.total());
    }
  }

  private static Probe runCompiled(Fixture f, ExBudget ceiling) {
    CompiledProgram program = CompiledProgram.compile(f.validator());
    CostModel cost = new CostModel(ceiling);
    try {
      CekMachine.CekValue value = CompiledCek.runApplied(program, f.args(), cost, PARAMS);
      return new Probe(true, canon(value), null, cost.total());
    } catch (RuntimeException e) {
      return new Probe(false, null, failureOf(e), cost.total());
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

  private static void nodeTextInto(CompiledProgram.Node node, StringBuilder sb, int depth) {
    if (node == null || depth <= 0) {
      sb.append(node == null ? "null" : "..");
      return;
    }
    sb.append("op=").append(node.op).append(",ix=").append(node.ix);
    if (node.k instanceof UplcAst.Const c) {
      sb.append(",k=").append(c);
    } else if (node.k instanceof UplcAst.BuiltinFunction fn) {
      sb.append(",k=").append(fn);
    } else if (node.k instanceof BigInteger tag) {
      sb.append(",k=tag").append(tag);
    }
    sb.append(",group=").append(node.group);
    if (node.a != null) {
      sb.append(",a{");
      nodeTextInto(node.a, sb, depth - 1);
      sb.append('}');
    }
    if (node.b != null) {
      sb.append(",b{");
      nodeTextInto(node.b, sb, depth - 1);
      sb.append('}');
    }
    if (node.kids != null && node.kids.length > 0) {
      sb.append(",kids[").append(node.kids.length).append(']');
    }
  }

  // ── tier parity ─────────────────────────────────────────────────────────

  /** L2a prefix and L2b compiled tiers agree with the baseline on every fixture. */
  @Test
  void prefixAndCompiledAgreeWithBaseline() {
    int seq = 0;
    for (Fixture f : fixtures()) {
      if (f.name().equals("error")
          || f.name().equals("divZero")
          || f.name().equals("singleClosure")) {
        continue;
      }
      UplcAst.Term applied = appliedOf(f);
      Probe base = runBaselineCounted(applied);
      assertTrue(base.ok(), f.name() + " baseline must succeed: " + base.failure());
      byte[] flat = new byte[] {(byte) 0xA0, (byte) seq++, (byte) f.name().length()};
      assertProbeEquals(f.name() + " prefix", base, runPrefix(f, anchorFor(f, flat), null));
      assertProbeEquals(f.name() + " compiled", base, runCompiled(f, null));
    }
  }

  /** Failing fixtures agree on exception class, message and spent budget. */
  @Test
  void failingFixturesAgreeOnExceptionAndSpent() {
    List<Fixture> failing =
        fixtures().stream()
            .filter(f -> f.name().equals("error") || f.name().equals("divZero"))
            .toList();
    assertEquals(2, failing.size(), "error and divZero fixtures");
    int seq = 0;
    for (Fixture error : failing) {
      UplcAst.Term applied = appliedOf(error);
      Probe base = runBaselineCounted(applied);
      assertTrue(!base.ok(), error.name() + " baseline must fail");
      assertTrue(
          base.failure().startsWith(CekMachine.CekException.class.getName()), base.failure());
      byte[] flat = new byte[] {(byte) 0xE0, (byte) seq++};
      assertProbeEquals(
          error.name() + " prefix", base, runPrefix(error, anchorFor(error, flat), null));
      assertProbeEquals(error.name() + " compiled", base, runCompiled(error, null));
    }
  }

  /** A single application must still return a closure on every tier, with the same flag. */
  @Test
  void singleApplicationStaysAClosureOnEveryTier() {
    Fixture f =
        fixtures().stream().filter(x -> x.name().equals("singleClosure")).findFirst().orElseThrow();
    UplcAst.Term applied = appliedOf(f);
    CostModel baseCost = new CostModel();
    CekMachine.CekValue baseValue;
    try {
      baseValue = CekMachine.evaluateWithinBudget(applied, baseCost, PARAMS).value();
    } catch (RuntimeException e) {
      throw new AssertionError("singleClosure baseline must succeed", e);
    }
    assertInstanceOf(CekMachine.CekValue.Delayed.class, baseValue);
    assertEquals(false, ((CekMachine.CekValue.Delayed) baseValue).fromDelay());

    byte[] flat = new byte[] {(byte) 0xA1, 0x01};
    CostModel prefixCost = new CostModel();
    PrefixTemplate template = prefixAfterAsync(anchorFor(f, flat), new CostModel());
    assertNotNull(template);
    prefixCost.chargePrefix(template, 1);
    CekMachine.CekValue prefixValue =
        CekMachine.evaluateApplied(template.value(), argTermsOf(f), prefixCost, PARAMS);
    assertInstanceOf(CekMachine.CekValue.Delayed.class, prefixValue);

    CompiledProgram program = CompiledProgram.compile(f.validator());
    CostModel compiledCost = new CostModel();
    CekMachine.CekValue compiledValue =
        CompiledCek.runApplied(program, f.args(), compiledCost, PARAMS);
    assertInstanceOf(CekMachine.CekValue.NodeClosure.class, compiledValue);
    assertEquals(false, ((CekMachine.CekValue.NodeClosure) compiledValue).fromDelay());
    assertEquals(baseCost.total(), prefixCost.total(), "prefix closure spend");
    assertEquals(baseCost.total(), compiledCost.total(), "compiled closure spend");
  }

  /**
   * A saturated builtin whose later argument is a variable must evaluate that argument in the
   * caller's environment: {@code \y -> addInteger [(\x -> x) 5] y} applied to {@code 100} is {@code
   * 105}. The compiled tier collects call arguments left-to-right, so evaluating the first argument
   * must not leak its environment into the second.
   */
  @Test
  void callBuiltinLaterArgEvaluatedInCallerEnv() {
    UplcAst.Term validator =
        parseValidator("(lam y [[(builtin addInteger) [(lam x x) (con integer 5)]] y])");
    Fixture f = new Fixture("callArgEnv", validator, List.of(intConst(100)));
    UplcAst.Term applied = appliedOf(f);
    Probe base = runBaselineCounted(applied);
    assertTrue(base.ok(), "callArgEnv baseline must succeed: " + base.failure());
    assertEquals("Con(IntegerValue[value=105])", base.canon(), "baseline value");
    assertProbeEquals("callArgEnv compiled", base, runCompiled(f, null));
  }

  /**
   * An {@code ifThenElse} whose condition calls a lambda must evaluate the branches in the caller's
   * environment: {@code \y -> force (ifThenElse [(lam x x) True] (delay y) (delay 0))} applied to
   * {@code 100} is {@code 100}, and the {@code False} mirror selects the {@code else} branch's
   * outer variable. The compiled tier evaluates the condition with {@code curEnv} mutated, so the
   * pending branch must restore the environment captured at dispatch.
   */
  @Test
  void ifConditionCallingLambdaRestoresCallerEnvForBranches() {
    UplcAst.Term trueValidator =
        parseValidator(
            "(lam y (force [[[(force (builtin ifThenElse)) [(lam x x) (con bool True)]] (delay y)]"
                + " (delay (con integer 0))]))");
    Fixture trueFixture = new Fixture("ifCondTrue", trueValidator, List.of(intConst(100)));
    UplcAst.Term trueApplied = appliedOf(trueFixture);
    Probe trueBase = runBaselineCounted(trueApplied);
    assertTrue(trueBase.ok(), "ifCondTrue baseline must succeed: " + trueBase.failure());
    assertEquals("Con(IntegerValue[value=100])", trueBase.canon(), "baseline value");
    assertProbeEquals("ifCondTrue compiled", trueBase, runCompiled(trueFixture, null));

    UplcAst.Term falseValidator =
        parseValidator(
            "(lam y (force [[[(force (builtin ifThenElse)) [(lam x x) (con bool False)]]"
                + " (delay (con integer 0))] (delay y)]))");
    Fixture falseFixture = new Fixture("ifCondFalse", falseValidator, List.of(intConst(100)));
    UplcAst.Term falseApplied = appliedOf(falseFixture);
    Probe falseBase = runBaselineCounted(falseApplied);
    assertTrue(falseBase.ok(), "ifCondFalse baseline must succeed: " + falseBase.failure());
    assertEquals("Con(IntegerValue[value=100])", falseBase.canon(), "baseline value");
    assertProbeEquals("ifCondFalse compiled", falseBase, runCompiled(falseFixture, null));
  }

  /** Budget sweeps: every tier agrees with the baseline at 0, startup, peak∓1 and spend∓1. */
  @Test
  void budgetSweepAgreesOnEveryTier() {
    List<Fixture> swept =
        fixtures().stream()
            .filter(
                f ->
                    !f.name().equals("error")
                        && !f.name().equals("divZero")
                        && !f.name().equals("singleClosure"))
            .toList();
    int seq = 0;
    for (Fixture f : swept) {
      UplcAst.Term applied = appliedOf(f);
      Probe exact = runBaselineCounted(applied);
      assertTrue(exact.ok(), f.name() + " must succeed unbounded: " + exact.failure());
      ExBudget spend = exact.spent();
      byte[] flat = new byte[] {(byte) 0xB0, (byte) seq++};
      PlutusProgramCache.Decoded anchor = anchorFor(f, flat);
      CostModel counting = new CostModel();
      PrefixTemplate template = prefixAfterAsync(anchor, counting);
      assertNotNull(template, "template for " + f.name());
      PrefixTemplate.CostedPrefix costed = template.costedFor(new CostModel());
      ExBudget startup = new CostModel().machineCosts().startup();
      long peakCpu = costed.peakCpu[f.args().size()];
      long peakMem = costed.peakMem[f.args().size()];
      long[] points = {
        0L,
        Math.min(startup.cpu(), spend.cpu()),
        Math.max(0L, peakCpu - 1),
        peakCpu,
        Math.max(0L, spend.cpu() - 1),
        spend.cpu()
      };
      long[] memPoints = {
        0L,
        Math.min(startup.memory(), spend.memory()),
        Math.max(0L, peakMem - 1),
        peakMem,
        Math.max(0L, spend.memory() - 1),
        spend.memory()
      };
      for (int i = 0; i < points.length; i++) {
        ExBudget ceiling = new ExBudget(points[i], memPoints[i]);
        Probe base = runBaseline(applied, ceiling);
        assertProbeEquals(f.name() + " prefix @" + ceiling, base, runPrefix(f, anchor, ceiling));
        assertProbeEquals(f.name() + " compiled @" + ceiling, base, runCompiled(f, ceiling));
      }
    }
  }

  /** Negative step costs take the exact slow path on every tier with identical verdicts. */
  @Test
  void negativeCoefficientModelsAgreeOnEveryTier() {
    CostModel.CekMachineCosts base = new CostModel().machineCosts();
    CostModel.CekMachineCosts singleNeg = negated(base, CostModel.STEP_VAR, CostModel.STEP_VAR);
    CostModel.CekMachineCosts allNeg = negated(base, -1, -1);
    List<Fixture> swept =
        fixtures().stream().filter(f -> !f.name().equals("singleClosure")).toList();
    int seq = 0;
    for (CostModel.CekMachineCosts machine : List.of(singleNeg, allNeg)) {
      CostModelFromFlat.CostModelParts parts =
          new CostModelFromFlat.CostModelParts(machine, BuiltinCostModel.DEFAULT);
      for (Fixture f : swept) {
        UplcAst.Term applied = appliedOf(f);
        Probe baseline = runWithParts(applied, parts, null);
        byte[] flat = new byte[] {(byte) 0xC0, (byte) seq++};
        assertProbeEquals(
            f.name() + " negative prefix",
            baseline,
            runPrefixWithParts(f, anchorFor(f, flat), parts, null));
        assertProbeEquals(
            f.name() + " negative compiled", baseline, runCompiledWithParts(f, parts, null));
        Probe exact = baseline;
        if (exact.ok()) {
          ExBudget under =
              new ExBudget(
                  Math.max(0L, exact.spent().cpu() - 1), Math.max(0L, exact.spent().memory() - 1));
          Probe baseUnder = runWithParts(applied, parts, under);
          assertProbeEquals(
              f.name() + " negative prefix under",
              baseUnder,
              runPrefixWithParts(f, anchorFor(f, flat), parts, under));
          assertProbeEquals(
              f.name() + " negative compiled under",
              baseUnder,
              runCompiledWithParts(f, parts, under));
        }
      }
    }
  }

  private static CostModel.CekMachineCosts negated(
      CostModel.CekMachineCosts base, int cpuKind, int memKind) {
    long[] cpu = base.stepCpu().clone();
    long[] mem = base.stepMem().clone();
    if (cpuKind < 0) {
      for (int i = 0; i < cpu.length; i++) {
        cpu[i] = -cpu[i];
      }
    } else {
      cpu[cpuKind] = -cpu[cpuKind];
    }
    if (memKind < 0) {
      for (int i = 0; i < mem.length; i++) {
        mem[i] = -mem[i];
      }
    } else {
      mem[memKind] = -mem[memKind];
    }
    return new CostModel.CekMachineCosts(
        base.startup(),
        base.var(),
        base.constant(),
        base.lambda(),
        base.delay(),
        base.force(),
        base.apply(),
        base.builtin(),
        base.constr(),
        base.casee(),
        cpu,
        mem);
  }

  private static Probe runWithParts(
      UplcAst.Term applied, CostModelFromFlat.CostModelParts parts, ExBudget ceiling) {
    CostModel cost = new CostModel(parts, ceiling, VARIANT);
    try {
      CekMachine.EvalResult result = CekMachine.evaluateWithinBudget(applied, cost, PARAMS);
      return new Probe(true, canon(result.value()), null, cost.total());
    } catch (RuntimeException e) {
      return new Probe(false, null, failureOf(e), cost.total());
    }
  }

  private static Probe runPrefixWithParts(
      Fixture f,
      PlutusProgramCache.Decoded anchor,
      CostModelFromFlat.CostModelParts parts,
      ExBudget ceiling) {
    CostModel counting = new CostModel(parts, null, VARIANT);
    PrefixTemplate template = prefixAfterAsync(anchor, counting);
    assertNotNull(template, "negative template must build for " + f.name());
    CostModel cost = new CostModel(parts, ceiling, VARIANT);
    try {
      cost.chargePrefix(template, f.args().size());
      CekMachine.CekValue fun =
          CekMachine.evaluateApplied(template.value(), argTermsOf(f), cost, PARAMS);
      return new Probe(true, canon(fun), null, cost.total());
    } catch (RuntimeException e) {
      return new Probe(false, null, failureOf(e), cost.total());
    }
  }

  private static Probe runCompiledWithParts(
      Fixture f, CostModelFromFlat.CostModelParts parts, ExBudget ceiling) {
    CompiledProgram program = CompiledProgram.compile(f.validator());
    CostModel cost = new CostModel(parts, ceiling, VARIANT);
    try {
      CekMachine.CekValue value = CompiledCek.runApplied(program, f.args(), cost, PARAMS);
      return new Probe(true, canon(value), null, cost.total());
    } catch (RuntimeException e) {
      return new Probe(false, null, failureOf(e), cost.total());
    }
  }

  /** The L3 region tier agrees with the baseline once its regions install. */
  @Test
  void regionTierAgreesWithBaseline() throws Exception {
    String prevIr = System.getProperty(CompiledProgram.ENABLE_PROPERTY);
    String prevRegion = System.getProperty(CompiledRegion.ENABLE_PROPERTY);
    System.setProperty(CompiledProgram.ENABLE_PROPERTY, "true");
    System.setProperty(CompiledRegion.ENABLE_PROPERTY, "true");
    try {
      Fixture f =
          fixtures().stream().filter(x -> x.name().equals("delayForce")).findFirst().orElseThrow();
      UplcAst.Term applied = appliedOf(f);
      Probe base = runBaselineCounted(applied);
      assertTrue(base.ok(), "delayForce baseline must succeed: " + base.failure());
      // The region compiler is one daemon thread shared by every test in this JVM, behind a
      // bounded queue that drops offers when full. Let earlier tests' offers drain first, so this
      // program's single offer is not dropped, then wait for the asynchronous install by time
      // rather than by iteration count: on a slow runner 400 runs finish before the compile does.
      long deadline = System.currentTimeMillis() + 60_000L;
      while (CompiledRegion.pendingRegions() > 0 && System.currentTimeMillis() < deadline) {
        Thread.sleep(10);
      }
      long installedBefore = CompiledRegion.regionsInstalled();
      CompiledProgram program = CompiledProgram.compile(f.validator());
      Probe last = null;
      boolean served = false;
      for (int i = 0; System.currentTimeMillis() < deadline; i++) {
        CostModel cost = new CostModel();
        CekMachine.CekValue value = CompiledCek.runApplied(program, f.args(), cost, PARAMS);
        last = new Probe(true, canon(value), null, cost.total());
        if (CompiledRegion.regionsInstalled() > installedBefore) {
          served = true;
          break;
        }
        if (i >= 400) {
          Thread.sleep(10); // long past the hot threshold: the offer is queued, let it compile
        }
      }
      assertTrue(served, "an L3 region must install for the delayForce program");
      assertProbeEquals("region", base, last);
      CostModel cost = new CostModel();
      CekMachine.CekValue value = CompiledCek.runApplied(program, f.args(), cost, PARAMS);
      assertProbeEquals("region rerun", base, new Probe(true, canon(value), null, cost.total()));
    } finally {
      restoreProperty(CompiledProgram.ENABLE_PROPERTY, prevIr);
      restoreProperty(CompiledRegion.ENABLE_PROPERTY, prevRegion);
    }
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  /** Compile-gate thresholds: prefix from the 2nd use, IR from the 4th, each gated by its flag. */
  @Test
  void heatThresholdsGateEachTier() {
    Fixture f = fixtures().stream().filter(x -> x.name().equals("unit1")).findFirst().orElseThrow();
    byte[] flat = new byte[] {(byte) 0xD0, 0x01};
    PlutusProgramCache.Decoded anchor = anchorFor(f, flat);
    assertNull(
        PrefixTemplate.forUses(
            anchor, 1, VARIANT, PARAMS, new CostModel(), RECORD_CEILING, LOG_CAP),
        "prefix must not build on the first use");
    assertNotNull(
        prefixAfterAsync(anchor, new CostModel()),
        "prefix builds asynchronously on the second use");
    assertNull(CompiledProgram.forUses(anchor, 3), "IR must not compile before the 4th use");
    CompiledProgram.forUses(anchor, 4);
    try {
      CompiledProgram.awaitPendingForTest(5_000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
    assertNotNull(
        CompiledProgram.forUses(anchor, 4), "IR compiles asynchronously on the 4th use by default");
    String prevIr = System.getProperty(CompiledProgram.ENABLE_PROPERTY);
    System.setProperty(CompiledProgram.ENABLE_PROPERTY, "false");
    try {
      assertNull(CompiledProgram.forUses(anchor, 100), "IR stays off when explicitly disabled");
    } finally {
      restoreProperty(CompiledProgram.ENABLE_PROPERTY, prevIr);
    }
  }

  // ── L1 cache semantics ──────────────────────────────────────────────────

  private static ProgramKey keyOf(byte[] seed) {
    byte[] hash = new byte[28];
    System.arraycopy(seed, 0, hash, 0, Math.min(seed.length, hash.length));
    return new ProgramKey(
        BytesKey.of(hash),
        CostModelParamOrder.PlutusLanguage.PLUTUS_V3,
        12,
        PlutusRules.DIJKSTRA_1_71);
  }

  private static UplcAst.Program unitProgram() {
    return new UplcAst.Program(UplcAst.Version.V1_1_0, parseValidator("(lam ctx (con unit ()))"));
  }

  @Test
  void programCacheLookupMissInstallAndHit() {
    PlutusProgramCache.clear();
    try {
      byte[] flat = {0x01, 0x02, 0x03};
      ProgramKey key = keyOf(new byte[] {0x11});
      assertNull(PlutusProgramCache.lookup(key, flat), "empty cache misses");
      PlutusProgramCache.Decoded fresh = new PlutusProgramCache.Decoded(flat, unitProgram());
      PlutusProgramCache.Entry adopted = PlutusProgramCache.install(key, fresh);
      assertSame(fresh, adopted, "first install wins");
      assertSame(fresh, PlutusProgramCache.lookup(key, flat), "installed entry hits");
    } finally {
      PlutusProgramCache.clear();
    }
  }

  @Test
  void programCacheHashCollisionServesNothing() {
    PlutusProgramCache.clear();
    try {
      ProgramKey key = keyOf(new byte[] {0x22});
      byte[] flatA = {0x0A};
      byte[] flatB = {0x0B};
      PlutusProgramCache.Decoded first = new PlutusProgramCache.Decoded(flatA, unitProgram());
      assertSame(first, PlutusProgramCache.install(key, first));
      assertNull(PlutusProgramCache.lookup(key, flatB), "different bytes on the same key miss");
      PlutusProgramCache.DecodeFailed other = new PlutusProgramCache.DecodeFailed(flatB, "boom");
      assertSame(other, PlutusProgramCache.install(key, other), "collision keeps caller verdict");
      assertNull(
          PlutusProgramCache.lookup(key, flatB),
          "colliding bytes miss: the caller uses its own verdict");
      assertSame(first, PlutusProgramCache.lookup(key, flatA), "winner stays cached");
    } finally {
      PlutusProgramCache.clear();
    }
  }

  @Test
  void programCacheWinnerAdoptionOnIdenticalBytes() {
    PlutusProgramCache.clear();
    try {
      ProgramKey key = keyOf(new byte[] {0x33});
      byte[] flat = {0x07, 0x07};
      PlutusProgramCache.Decoded first = new PlutusProgramCache.Decoded(flat, unitProgram());
      PlutusProgramCache.Decoded second = new PlutusProgramCache.Decoded(flat, unitProgram());
      assertSame(first, PlutusProgramCache.install(key, first));
      assertSame(first, PlutusProgramCache.install(key, second), "identical bytes adopt winner");
    } finally {
      PlutusProgramCache.clear();
    }
  }

  @Test
  void programCacheFailureVerdictsRoundTrip() {
    PlutusProgramCache.clear();
    try {
      ProgramKey decodeKey = keyOf(new byte[] {0x44});
      byte[] badFlat = {0x00};
      PlutusProgramCache.DecodeFailed failed = new PlutusProgramCache.DecodeFailed(badFlat, "nope");
      PlutusProgramCache.install(decodeKey, failed);
      assertInstanceOf(
          PlutusProgramCache.DecodeFailed.class, PlutusProgramCache.lookup(decodeKey, badFlat));
      assertEquals(
          "nope",
          ((PlutusProgramCache.DecodeFailed) PlutusProgramCache.lookup(decodeKey, badFlat))
              .message());
      ProgramKey scopeKey = keyOf(new byte[] {0x55});
      byte[] scopeFlat = {0x01};
      PlutusProgramCache.ScopeFailed scopeFailed =
          new PlutusProgramCache.ScopeFailed(scopeFlat, unitProgram(), "scope");
      PlutusProgramCache.install(scopeKey, scopeFailed);
      assertInstanceOf(
          PlutusProgramCache.ScopeFailed.class, PlutusProgramCache.lookup(scopeKey, scopeFlat));
    } finally {
      PlutusProgramCache.clear();
    }
  }

  // ── byte[] immutability ─────────────────────────────────────────────────

  @Test
  void constantBytesAreDefensivelyCopied() {
    byte[] src = {0x01, 0x02, 0x03};
    UplcAst.Const.ByteStringValue strings = new UplcAst.Const.ByteStringValue(src);
    src[0] = (byte) 0xFF;
    assertArrayEquals(new byte[] {0x01, 0x02, 0x03}, strings.bytes());

    byte[] cbor = {(byte) 0xD8, 0x79, (byte) 0x80};
    UplcAst.Const.DataValue data = new UplcAst.Const.DataValue(cbor);
    cbor[0] = 0x00;
    assertArrayEquals(new byte[] {(byte) 0xD8, 0x79, (byte) 0x80}, data.cbor());

    byte[] compressed = new byte[48];
    UplcAst.Const.Bls12_381_G1_Element g1 = new UplcAst.Const.Bls12_381_G1_Element(compressed);
    compressed[0] = 0x11;
    assertArrayEquals(new byte[48], g1.compressed());

    byte[] ml = new byte[192];
    UplcAst.Const.Bls12_381_MlResult mlResult = new UplcAst.Const.Bls12_381_MlResult(ml);
    ml[0] = 0x11;
    assertArrayEquals(new byte[192], mlResult.bytes());
  }

  @Test
  void programCacheFlatsAreDefensivelyCopied() {
    PlutusProgramCache.clear();
    try {
      byte[] flat = {0x01, 0x02};
      ProgramKey key = keyOf(new byte[] {0x66});
      PlutusProgramCache.Decoded decoded = new PlutusProgramCache.Decoded(flat, unitProgram());
      flat[0] = (byte) 0xFF;
      PlutusProgramCache.install(key, decoded);
      assertNotNull(
          PlutusProgramCache.lookup(key, new byte[] {0x01, 0x02}),
          "mutating the install array must not change the cached bytes");
      assertNull(
          PlutusProgramCache.lookup(key, new byte[] {(byte) 0xFF, 0x02}),
          "mutated bytes must miss");
      byte[] fetched =
          ((PlutusProgramCache.Decoded) PlutusProgramCache.lookup(key, new byte[] {0x01, 0x02}))
              .flat();
      fetched[0] = (byte) 0x77;
      assertNotNull(
          PlutusProgramCache.lookup(key, new byte[] {0x01, 0x02}),
          "mutating a fetched copy must not change the cached bytes");
    } finally {
      PlutusProgramCache.clear();
    }
  }

  // ── concurrency ─────────────────────────────────────────────────────────

  @Test
  void sixteenThreadsAgreeOnEveryTier() throws Exception {
    List<Fixture> lane =
        fixtures().stream()
            .filter(
                f ->
                    !f.name().equals("error")
                        && !f.name().equals("divZero")
                        && !f.name().equals("singleClosure"))
            .toList();
    List<Probe> expected = new ArrayList<>();
    List<byte[]> flats = new ArrayList<>();
    int seq = 0;
    for (Fixture f : lane) {
      expected.add(runBaselineCounted(appliedOf(f)));
      flats.add(new byte[] {(byte) 0xF0, (byte) seq++});
    }
    for (Probe p : expected) {
      assertTrue(p.ok(), "lane baseline must succeed: " + p.failure());
    }
    ExecutorService pool = Executors.newFixedThreadPool(16);
    CountDownLatch gate = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int t = 0; t < 16; t++) {
        futures.add(
            pool.submit(
                () -> {
                  try {
                    gate.await();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                  }
                  for (int i = 0; i < lane.size(); i++) {
                    Fixture f = lane.get(i);
                    UplcAst.Term applied = appliedOf(f);
                    assertProbeEquals(
                        "thread baseline", expected.get(i), runBaselineCounted(applied));
                    assertProbeEquals(
                        "thread prefix",
                        expected.get(i),
                        runPrefix(f, anchorFor(f, flats.get(i)), null));
                    assertProbeEquals("thread compiled", expected.get(i), runCompiled(f, null));
                  }
                  return null;
                }));
      }
      gate.countDown();
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  // ── CLOCK eviction ──────────────────────────────────────────────────────

  @Test
  void clockEvictionBoundsTrackedWeight() {
    PlutusProgramCache.clear();
    try {
      long budget = PlutusProgramCache.budgetBytes();
      byte[] flat = new byte[2048];
      int installs = 200;
      for (int i = 0; i < installs; i++) {
        flat[0] = (byte) i;
        flat[1] = (byte) (i >>> 8);
        byte[] seed = new byte[28];
        seed[0] = (byte) i;
        seed[1] = (byte) (i >>> 8);
        PlutusProgramCache.install(
            keyOf(seed), new PlutusProgramCache.Decoded(flat, unitProgram()));
      }
      assertTrue(
          PlutusProgramCache.weightBytes() <= budget,
          "tracked weight " + PlutusProgramCache.weightBytes() + " exceeds budget " + budget);
      long totalWeight = (long) installs * flat.length * 32L;
      if (totalWeight > budget) {
        assertTrue(PlutusProgramCache.size() < installs, "eviction must drop entries over budget");
      }
    } finally {
      PlutusProgramCache.clear();
    }
    assertEquals(0, PlutusProgramCache.size(), "clear empties the cache");
    assertEquals(0L, PlutusProgramCache.weightBytes(), "clear releases the weight");
  }

  // ── fast/slow (stack-peeking fusion) parity ───────────────────────────────

  /**
   * The recording sink forces {@code runCore} through its exact slow step path at identical costs,
   * so the normal fast path and the tallying ({@code fSlow}) path must agree on value, spend and
   * failure at every budget ceiling. Each fusion shape below is swept across every step boundary in
   * both dimensions: ceilings walk from zero through each observed post-charge spend, which visits
   * every verdict transition of the deterministic charge sequence.
   */
  private static Probe runFastFusion(UplcAst.Term term, ExBudget ceiling) {
    CostModel cost = ceiling == null ? new CostModel() : new CostModel(ceiling);
    try {
      CekMachine.EvalResult result = CekMachine.evaluateWithinBudget(term, cost, PARAMS);
      return new Probe(true, canon(result.value()), null, cost.total());
    } catch (RuntimeException e) {
      return new Probe(false, null, failureOf(e), cost.total());
    }
  }

  private static Probe runSlowFusion(UplcAst.Term term, ExBudget ceiling) {
    CostModel cost = ceiling == null ? new CostModel() : new CostModel(ceiling);
    cost.setChargeLog(new PrefixTemplate.ChargeLog(LOG_CAP));
    try {
      CekMachine.EvalResult result = CekMachine.evaluateWithinBudget(term, cost, PARAMS);
      return new Probe(true, canon(result.value()), null, cost.total());
    } catch (RuntimeException e) {
      return new Probe(false, null, failureOf(e), cost.total());
    }
  }

  /** Sweep both budget dimensions across every step boundary, fast vs slow. */
  private static void assertFusionSweep(String name, UplcAst.Term term) {
    Probe exact = runFastFusion(term, null);
    assertProbeEquals(name + " unbounded", exact, runSlowFusion(term, null));
    sweepFusionDimension(name + " cpu", term, exact, true);
    sweepFusionDimension(name + " mem", term, exact, false);
  }

  private static void sweepFusionDimension(
      String name, UplcAst.Term term, Probe exact, boolean cpu) {
    long target = cpu ? exact.spent().cpu() : exact.spent().memory();
    long ceiling = 0;
    for (int i = 0; i < 10_000; i++) {
      ExBudget limit =
          cpu ? new ExBudget(ceiling, Long.MAX_VALUE) : new ExBudget(Long.MAX_VALUE, ceiling);
      Probe fast = runFastFusion(term, limit);
      assertProbeEquals(name + "@" + ceiling, fast, runSlowFusion(term, limit));
      if (ceiling >= target) {
        assertProbeEquals(name + " target@" + ceiling, exact, fast);
        return;
      }
      long spent = cpu ? fast.spent().cpu() : fast.spent().memory();
      ceiling = Math.max(ceiling + 1, spent);
    }
    throw new AssertionError(name + ": sweep did not converge");
  }

  private static UplcAst.Term forceForceTerm(UplcAst.BuiltinFunction fn) {
    return new UplcAst.Term.Force(new UplcAst.Term.Force(new UplcAst.Term.Builtin(fn.index())));
  }

  private static UplcAst.Term chooseListTerm(UplcAst.Const list, long nilBranch, long consBranch) {
    UplcAst.Term forced =
        new UplcAst.Term.Force(
            new UplcAst.Term.Force(
                new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.CHOOSE_LIST.index())));
    UplcAst.Term applied = new UplcAst.Term.Apply(forced, new UplcAst.Term.Constant(list));
    UplcAst.Term nilCase =
        new UplcAst.Term.Apply(
            applied, new UplcAst.Term.Delay(new UplcAst.Term.Constant(intConst(nilBranch))));
    UplcAst.Term consCase =
        new UplcAst.Term.Apply(
            nilCase, new UplcAst.Term.Delay(new UplcAst.Term.Constant(intConst(consBranch))));
    return new UplcAst.Term.Force(consCase);
  }

  /** Fusion 1: {@code Force(Force(Builtin))} agrees fast-vs-slow at every step. */
  @Test
  void fusedDoubleForceParity() {
    assertFusionSweep("ffChooseList", forceForceTerm(UplcAst.BuiltinFunction.CHOOSE_LIST));
    assertFusionSweep("ffAddInteger", forceForceTerm(UplcAst.BuiltinFunction.ADD_INTEGER));
    assertFusionSweep("ffIfThenElse", forceForceTerm(UplcAst.BuiltinFunction.IF_THEN_ELSE));
  }

  /** Fusion 2: {@code ifThenElse}/{@code chooseList} stack-peeking agrees at every step. */
  @Test
  void fusedChoiceParity() {
    assertFusionSweep(
        "ifTrue",
        parseValidator(
            "(force [[[(force (builtin ifThenElse)) (con bool True)] (delay (con integer 1))]"
                + " (delay (con integer 2))])"));
    assertFusionSweep(
        "ifFalse",
        parseValidator(
            "(force [[[(force (builtin ifThenElse)) (con bool False)] (delay (con integer 1))]"
                + " (delay (con integer 2))])"));
    assertFusionSweep("chooseNil", chooseListTerm(new UplcAst.Const.ProtoList(List.of()), 10, 20));
    assertFusionSweep(
        "chooseCons", chooseListTerm(new UplcAst.Const.ProtoList(List.of(intConst(1))), 10, 20));
  }

  /** {@code chooseUnit () (\\x -> x)}: special-builtin saturation agrees at every step. */
  @Test
  void fusedChooseUnitParity() {
    assertFusionSweep(
        "chooseUnit", parseValidator("[[(force (builtin chooseUnit)) (con unit ())] (lam x x)]"));
  }

  /** Fusion 3: 2-arg builtins agree fast-vs-slow at every step (leaf, non-leaf, errors). */
  @Test
  void fusedBuiltin2Parity() {
    assertFusionSweep(
        "addLeaf", parseValidator("[[(builtin addInteger) (con integer 40)] (con integer 2)]"));
    assertFusionSweep(
        "addNested",
        parseValidator(
            "[[(builtin addInteger) (con integer 1)]"
                + " [[(builtin addInteger) (con integer 2)] (con integer 3)]]"));
    assertFusionSweep(
        "addNonConstFirst", parseValidator("[[(builtin addInteger) (lam x x)] (con integer 1)]"));
    assertFusionSweep(
        "addNonConstLeafSecond",
        parseValidator("[[(builtin addInteger) (con integer 1)] (lam x x)]"));
    assertFusionSweep(
        "addNonConstNestedSecond",
        parseValidator("[[(builtin addInteger) (con integer 1)] (force (delay (lam x x)))]"));
  }

  /** Apply function-head fusion agrees fast-vs-slow at every step. */
  @Test
  void fusedApplyHeadParity() {
    assertFusionSweep("lambdaVarLeaf", parseValidator("[(lam f [f (con integer 1)]) (lam x x)]"));
    assertFusionSweep(
        "lambdaVarNonLeaf", parseValidator("[(lam f [f [(lam x x) (con integer 1)]]) (lam y y)]"));
    assertFusionSweep(
        "delayHead", parseValidator("[(lam d [d (con integer 1)]) (delay (con integer 1))]"));
    assertFusionSweep("constHead", parseValidator("[(lam c [c (con integer 1)]) (con integer 5)]"));
    assertFusionSweep(
        "unboundHead",
        new UplcAst.Term.Apply(
            new UplcAst.Term.Variable(UplcAst.Name.deBruijn(99)),
            new UplcAst.Term.Constant(intConst(1))));
    assertFusionSweep(
        "unboundArg",
        new UplcAst.Term.Apply(
            new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.ADD_INTEGER.index()),
            new UplcAst.Term.Variable(UplcAst.Name.deBruijn(99))));
    assertFusionSweep("unIData", parseValidator("[(builtin unIData) (con data (I 1))]"));
    assertFusionSweep(
        "headListNoForce", parseValidator("[(builtin headList) (con (list integer) [1, 2])]"));
    assertFusionSweep(
        "forceHeadList",
        parseValidator("[(force (builtin headList)) (con (list integer) [1, 2])]"));
    assertFusionSweep(
        "forceForceFstPair",
        parseValidator("[(force (force (builtin fstPair))) (con (pair integer integer) (1, 2))]"));
    assertFusionSweep(
        "forceAddInteger", parseValidator("[(force (builtin addInteger)) (con integer 1)]"));
    assertFusionSweep(
        "forceForceIfThenElse",
        parseValidator("[(force (force (builtin ifThenElse))) (con integer 1)]"));
    assertFusionSweep(
        "partialApp",
        parseValidator("[(lam f [f (con integer 2)]) [(builtin addInteger) (con integer 1)]]"));
    assertFusionSweep(
        "ifLeaf",
        parseValidator(
            "(force [[[(force (builtin ifThenElse)) (con bool True)] (delay (con integer 1))]"
                + " (delay (con integer 2))])"));
    assertFusionSweep(
        "ifNonLeaf",
        parseValidator(
            "(force [[[(force (builtin ifThenElse)) [(lam x x) (con bool True)]]"
                + " (delay (con integer 1))] (delay (con integer 2))])"));
  }

  /** Curried {@code Lambda} fusion agrees fast-vs-slow at every step. */
  @Test
  void curriedLambdaFusionParity() {
    assertFusionSweep(
        "curry2LeafLeaf",
        parseValidator(
            "[[(lam x (lam y [[(builtin addInteger) x] y])) (con integer 3)] (con integer 4)]"));
    assertFusionSweep(
        "curry2LeafNonLeaf",
        parseValidator(
            "[[(lam x (lam y [[(builtin addInteger) x] y])) (con integer 3)]"
                + " [(lam w w) (con integer 4)]]"));
    assertFusionSweep(
        "curry3LeafLeafLeaf",
        parseValidator(
            "[[[(lam x (lam y (lam z [[(builtin addInteger) [[(builtin addInteger) x] y]] z])))"
                + " (con integer 1)] (con integer 2)] (con integer 3)]"));
    assertFusionSweep(
        "curry3NonLeaf",
        parseValidator(
            "[[[(lam x (lam y (lam z [[(builtin addInteger) [[(builtin addInteger) x] y]] z])))"
                + " (con integer 1)] [(lam w w) (con integer 2)]]"
                + " [[(builtin addInteger) (con integer 1)] (con integer 2)]]"));
    assertFusionSweep(
        "curryDistinctEnv",
        parseValidator(
            "[(lam k [[(lam x (lam y [[(builtin addInteger) k] [[(builtin addInteger) x] y]]))"
                + " (con integer 1)] [(lam k k) (con integer 99)]]) (con integer 10)]"));
    UplcAst.Term appliedOnce =
        parseValidator("[(lam x (lam y [[(builtin addInteger) x] y])) (con integer 1)]");
    assertFusionSweep(
        "curryUnboundSecond",
        new UplcAst.Term.Apply(appliedOnce, new UplcAst.Term.Variable(UplcAst.Name.deBruijn(99))));
  }

  // ── Wave 4 fusions ────────────────────────────────────────────────────────

  /** Slice 4.2: {@code Delay} + {@code FK_FORCE} fusion, including the polymorphic double-delay. */
  @Test
  void delayForceFusionParity() {
    UplcAst.Term simple = parseValidator("(force (delay (con integer 7)))");
    assertFusionSweep("delayForceSimple", simple);
    Probe simpleProbe = runFastFusion(simple, null);
    assertTrue(simpleProbe.ok(), "delayForceSimple must succeed: " + simpleProbe.failure());
    assertEquals("Con(IntegerValue[value=7])", simpleProbe.canon());

    UplcAst.Term poly =
        parseValidator("[(lam thunk (force (force thunk))) (delay (delay (lam x x)))]");
    assertFusionSweep("delayForcePoly", poly);
    Probe polyProbe = runFastFusion(poly, null);
    assertTrue(polyProbe.ok(), "delayForcePoly must succeed: " + polyProbe.failure());
    assertTrue(
        polyProbe.canon().startsWith("Closure(delay=false"),
        "poly must return a lambda closure: " + polyProbe.canon());
  }

  /** Slice 4.2: {@code Lambda} + {@code FK_APP_VALUE} fusion via multi-field Constr/Case. */
  @Test
  void lambdaAppValueFusionParity() {
    UplcAst.Term twoField =
        parseValidator(
            "(case (constr 1 (con integer 40) (con integer 2)) (con integer 0)"
                + " (lam a (lam b [[(builtin addInteger) a] b])))");
    assertFusionSweep("caseTwoFieldCurry", twoField);
    Probe twoProbe = runFastFusion(twoField, null);
    assertTrue(twoProbe.ok(), "caseTwoFieldCurry must succeed: " + twoProbe.failure());
    assertEquals("Con(IntegerValue[value=42])", twoProbe.canon());

    UplcAst.Term threeField =
        parseValidator(
            "(case (constr 0 (con integer 1) (con integer 2) (con integer 3))"
                + " (lam a (lam b (lam c [[(builtin addInteger) [[(builtin addInteger) a] b]] c])))"
                + " (con integer 0))");
    assertFusionSweep("caseThreeFieldCurry", threeField);
    Probe threeProbe = runFastFusion(threeField, null);
    assertTrue(threeProbe.ok(), "caseThreeFieldCurry must succeed: " + threeProbe.failure());
    assertEquals("Con(IntegerValue[value=6])", threeProbe.canon());
  }

  /** Slice 4.3: {@code Force(Variable)} fusion across thunk, lambda, unbound and budget. */
  @Test
  void forceVariableFusionParity() {
    UplcAst.Term thunk = parseValidator("[(lam v (force v)) (delay (con integer 7))]");
    assertFusionSweep("forceVarThunk", thunk);
    Probe thunkProbe = runFastFusion(thunk, null);
    assertTrue(thunkProbe.ok(), "forceVarThunk must succeed: " + thunkProbe.failure());
    assertEquals("Con(IntegerValue[value=7])", thunkProbe.canon());

    UplcAst.Term lam = parseValidator("[(lam v (force v)) (lam x x)]");
    assertFusionSweep("forceVarLambda", lam);
    Probe lamProbe = runFastFusion(lam, null);
    assertTrue(!lamProbe.ok(), "forceVarLambda must fail");
    assertTrue(
        lamProbe.failure().contains("Cannot force a lambda"),
        "forceVarLambda failure: " + lamProbe.failure());

    UplcAst.Term unbound =
        new UplcAst.Term.Force(new UplcAst.Term.Variable(UplcAst.Name.deBruijn(99)));
    assertFusionSweep("forceVarUnbound", unbound);
    Probe unboundProbe = runFastFusion(unbound, null);
    assertTrue(!unboundProbe.ok(), "forceVarUnbound must fail");
    assertTrue(
        unboundProbe.failure().contains("Unbound variable"),
        "forceVarUnbound failure: " + unboundProbe.failure());

    CostModel.CekMachineCosts costs = new CostModel().machineCosts();
    long forceCpu = costs.stepCpu()[CostModel.STEP_FORCE];
    long forceMem = costs.stepMem()[CostModel.STEP_FORCE];
    ExBudget forceOnly = new ExBudget(forceCpu, forceMem);
    Probe fastExhaust = runFastFusion(unbound, forceOnly);
    assertProbeEquals("forceVarExhaust", fastExhaust, runSlowFusion(unbound, forceOnly));
    assertTrue(!fastExhaust.ok(), "forceVarExhaust must fail");
    assertTrue(
        fastExhaust.failure().contains("BudgetExhausted"),
        "forceVarExhaust failure: " + fastExhaust.failure());
  }

  private static UplcAst.Const dataConst(String body) {
    UplcAst.Term term = parseValidator("(con data " + body + ")");
    return ((UplcAst.Term.Constant) term).value();
  }

  private static UplcAst.Term chooseDataTerm(
      UplcAst.Const data, List<UplcAst.Term> branches, boolean forceOuter) {
    UplcAst.Term acc =
        new UplcAst.Term.Force(
            new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.CHOOSE_DATA.index()));
    acc = new UplcAst.Term.Apply(acc, new UplcAst.Term.Constant(data));
    for (UplcAst.Term branch : branches) {
      acc = new UplcAst.Term.Apply(acc, branch);
    }
    if (forceOuter) {
      acc = new UplcAst.Term.Force(acc);
    }
    return acc;
  }

  private static List<UplcAst.Term> delayBranches(long... values) {
    List<UplcAst.Term> out = new ArrayList<>();
    for (long value : values) {
      out.add(new UplcAst.Term.Delay(new UplcAst.Term.Constant(intConst(value))));
    }
    return out;
  }

  private static List<UplcAst.Term> constBranches(long... values) {
    List<UplcAst.Term> out = new ArrayList<>();
    for (long value : values) {
      out.add(new UplcAst.Term.Constant(intConst(value)));
    }
    return out;
  }

  private static List<UplcAst.Term> lambdaBranches(long... values) {
    List<UplcAst.Term> out = new ArrayList<>();
    for (long value : values) {
      out.add(
          new UplcAst.Term.Lambda(
              UplcAst.Name.deBruijn(0), new UplcAst.Term.Constant(intConst(value))));
    }
    return out;
  }

  /** Slice 4.4: generalized choice fusion across every leaf branch shape. */
  @Test
  void generalizedChoiceFusionParity() {
    assertFusionSweep(
        "ifConstTrue",
        parseValidator(
            "[[[(force (builtin ifThenElse)) (con bool True)] (con integer 1)] (con integer 2)]"));
    Probe ifConst =
        runFastFusion(
            parseValidator(
                "[[[(force (builtin ifThenElse)) (con bool True)] (con integer 1)] (con integer"
                    + " 2)]"),
            null);
    assertTrue(ifConst.ok(), "ifConstTrue must succeed: " + ifConst.failure());
    assertEquals("Con(IntegerValue[value=1])", ifConst.canon());

    assertFusionSweep(
        "ifLambdaUnit",
        parseValidator(
            "[[[[(force (builtin ifThenElse)) (con bool False)] (lam x (con integer 1))]"
                + " (lam y (con integer 2))] (con unit ())]"));
    Probe ifLam =
        runFastFusion(
            parseValidator(
                "[[[[(force (builtin ifThenElse)) (con bool False)] (lam x (con integer 1))]"
                    + " (lam y (con integer 2))] (con unit ())]"),
            null);
    assertTrue(ifLam.ok(), "ifLambdaUnit must succeed: " + ifLam.failure());
    assertEquals("Con(IntegerValue[value=2])", ifLam.canon());

    assertFusionSweep(
        "ifVarForce",
        parseValidator(
            "[(lam t (force [[[(force (builtin ifThenElse)) (con bool True)] t]"
                + " (delay (con integer 0))])) (delay (con integer 1))]"));
    Probe ifVar =
        runFastFusion(
            parseValidator(
                "[(lam t (force [[[(force (builtin ifThenElse)) (con bool True)] t]"
                    + " (delay (con integer 0))])) (delay (con integer 1))]"),
            null);
    assertTrue(ifVar.ok(), "ifVarForce must succeed: " + ifVar.failure());
    assertEquals("Con(IntegerValue[value=1])", ifVar.canon());

    assertFusionSweep(
        "listConstNil",
        parseValidator(
            "[[[(force (force (builtin chooseList))) (con (list integer) [])]"
                + " (con integer 10)] (con integer 20)]"));
    assertFusionSweep(
        "listConstCons",
        parseValidator(
            "[[[(force (force (builtin chooseList))) (con (list integer) [1, 2])]"
                + " (con integer 10)] (con integer 20)]"));
    Probe listConst =
        runFastFusion(
            parseValidator(
                "[[[(force (force (builtin chooseList))) (con (list integer) [])]"
                    + " (con integer 10)] (con integer 20)]"),
            null);
    assertTrue(listConst.ok(), "listConstNil must succeed: " + listConst.failure());
    assertEquals("Con(IntegerValue[value=10])", listConst.canon());

    assertFusionSweep(
        "listLambdaNil",
        parseValidator(
            "[[[[(force (force (builtin chooseList))) (con (list integer) [])]"
                + " (lam x (con integer 10))] (lam y (con integer 20))] (con unit ())]"));
    Probe listLam =
        runFastFusion(
            parseValidator(
                "[[[[(force (force (builtin chooseList))) (con (list integer) [])]"
                    + " (lam x (con integer 10))] (lam y (con integer 20))] (con unit ())]"),
            null);
    assertTrue(listLam.ok(), "listLambdaNil must succeed: " + listLam.failure());
    assertEquals("Con(IntegerValue[value=10])", listLam.canon());

    assertFusionSweep(
        "listVarForce",
        parseValidator(
            "[(lam t (force [[[(force (force (builtin chooseList)))"
                + " (con (list integer) [1])] t] (delay (con integer 20))]))"
                + " (delay (con integer 10))]"));
    Probe listVar =
        runFastFusion(
            parseValidator(
                "[(lam t (force [[[(force (force (builtin chooseList)))"
                    + " (con (list integer) [1])] t] (delay (con integer 20))]))"
                    + " (delay (con integer 10))]"),
            null);
    assertTrue(listVar.ok(), "listVarForce must succeed: " + listVar.failure());
    assertEquals("Con(IntegerValue[value=20])", listVar.canon());

    UplcAst.Const constrData = dataConst("(Constr 0 [I 1])");
    UplcAst.Const mapData = dataConst("(Map [])");
    UplcAst.Const listData = dataConst("(List [I 1])");
    UplcAst.Const intData = dataConst("(I 1)");
    UplcAst.Const bytesData = dataConst("(B #00)");
    assertFusionSweep(
        "dataDelayConstr", chooseDataTerm(constrData, delayBranches(11, 22, 33, 44, 55), true));
    assertFusionSweep(
        "dataDelayMap", chooseDataTerm(mapData, delayBranches(11, 22, 33, 44, 55), true));
    assertFusionSweep(
        "dataDelayList", chooseDataTerm(listData, delayBranches(11, 22, 33, 44, 55), true));
    assertFusionSweep(
        "dataDelayInt", chooseDataTerm(intData, delayBranches(11, 22, 33, 44, 55), true));
    assertFusionSweep(
        "dataDelayBytes", chooseDataTerm(bytesData, delayBranches(11, 22, 33, 44, 55), true));
    Probe dataDelay =
        runFastFusion(chooseDataTerm(intData, delayBranches(11, 22, 33, 44, 55), true), null);
    assertTrue(dataDelay.ok(), "dataDelayInt must succeed: " + dataDelay.failure());
    assertEquals("Con(IntegerValue[value=44])", dataDelay.canon());

    UplcAst.Term dataConstTerm = chooseDataTerm(intData, constBranches(11, 22, 33, 44, 55), false);
    assertFusionSweep("dataConstInt", dataConstTerm);
    Probe dataConstProbe = runFastFusion(dataConstTerm, null);
    assertTrue(dataConstProbe.ok(), "dataConstInt must succeed: " + dataConstProbe.failure());
    assertEquals("Con(IntegerValue[value=44])", dataConstProbe.canon());

    UplcAst.Term dataLambdaTerm =
        new UplcAst.Term.Apply(
            chooseDataTerm(intData, lambdaBranches(11, 22, 33, 44, 55), false),
            new UplcAst.Term.Constant(unit()));
    assertFusionSweep("dataLambdaInt", dataLambdaTerm);
    Probe dataLambdaProbe = runFastFusion(dataLambdaTerm, null);
    assertTrue(dataLambdaProbe.ok(), "dataLambdaInt must succeed: " + dataLambdaProbe.failure());
    assertEquals("Con(IntegerValue[value=44])", dataLambdaProbe.canon());

    UplcAst.Term dataVarTerm =
        parseValidator(
            "[(lam t (force [[[[[[(force (builtin chooseData)) (con data (Constr 0 [I 1]))] t]"
                + " (delay (con integer 22))] (delay (con integer 33))]"
                + " (delay (con integer 44))] (delay (con integer 55))]))"
                + " (delay (con integer 11))]");
    assertFusionSweep("dataVarConstr", dataVarTerm);
    Probe dataVarProbe = runFastFusion(dataVarTerm, null);
    assertTrue(dataVarProbe.ok(), "dataVarConstr must succeed: " + dataVarProbe.failure());
    assertEquals("Con(IntegerValue[value=11])", dataVarProbe.canon());

    UplcAst.Term losingUnbound =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(
                new UplcAst.Term.Apply(
                    new UplcAst.Term.Force(
                        new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.IF_THEN_ELSE.index())),
                    new UplcAst.Term.Constant(new UplcAst.Const.BoolValue(true))),
                new UplcAst.Term.Constant(intConst(1))),
            new UplcAst.Term.Variable(UplcAst.Name.deBruijn(99)));
    assertFusionSweep("choiceLosingUnbound", losingUnbound);
    Probe losingProbe = runFastFusion(losingUnbound, null);
    assertTrue(!losingProbe.ok(), "choiceLosingUnbound must fail");
    assertTrue(
        losingProbe.failure().contains("Unbound variable"),
        "choiceLosingUnbound failure: " + losingProbe.failure());

    UplcAst.Const badData = new UplcAst.Const.DataValue(new byte[0]);
    UplcAst.Term badDataTerm = chooseDataTerm(badData, delayBranches(11, 22, 33, 44, 55), true);
    assertFusionSweep("choiceBadData", badDataTerm);
    Probe badProbe = runFastFusion(badDataTerm, null);
    assertTrue(!badProbe.ok(), "choiceBadData must fail");
    assertTrue(
        badProbe.failure().contains("Builtin CHOOSE_DATA failed"),
        "choiceBadData failure: " + badProbe.failure());
  }

  // ── Wave 5: left-spine unrolling, direct 2-arg fusion, tail + Con caching ──

  /** Slice 5.2: a deep {@code Apply} left spine evaluates and exhausts exactly at its spend. */
  @Test
  void deepApplyLeftSpineBudgetBoundaries() {
    UplcAst.Term term = new UplcAst.Term.Constant(intConst(0));
    int depth = 200;
    for (int i = 0; i < depth; i++) {
      UplcAst.Term step =
          new UplcAst.Term.Apply(
              new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.ADD_INTEGER.index()), term);
      term = new UplcAst.Term.Apply(step, new UplcAst.Term.Constant(intConst(1)));
    }
    Probe exact = runFastFusion(term, null);
    assertTrue(exact.ok(), "deep spine must succeed: " + exact.failure());
    assertEquals("Con(IntegerValue[value=200])", exact.canon());
    assertProbeEquals("deepSpine slow", exact, runSlowFusion(term, null));

    ExBudget spend = exact.spent();
    ExBudget underCpu = new ExBudget(spend.cpu() - 1, Long.MAX_VALUE);
    Probe fastUnderCpu = runFastFusion(term, underCpu);
    assertTrue(!fastUnderCpu.ok(), "deep spine must exhaust one cpu unit below spend");
    assertTrue(
        fastUnderCpu.failure().contains("BudgetExhausted"),
        "deep spine under-cpu failure: " + fastUnderCpu.failure());
    assertProbeEquals("deepSpine underCpu slow", fastUnderCpu, runSlowFusion(term, underCpu));

    ExBudget underMem = new ExBudget(Long.MAX_VALUE, spend.memory() - 1);
    Probe fastUnderMem = runFastFusion(term, underMem);
    assertTrue(!fastUnderMem.ok(), "deep spine must exhaust one memory unit below spend");
    assertTrue(
        fastUnderMem.failure().contains("BudgetExhausted"),
        "deep spine under-mem failure: " + fastUnderMem.failure());
    assertProbeEquals("deepSpine underMem slow", fastUnderMem, runSlowFusion(term, underMem));

    assertProbeEquals("deepSpine exact", exact, runFastFusion(term, spend));
    assertProbeEquals("deepSpine exact slow", exact, runSlowFusion(term, spend));
  }

  /**
   * Slice 5.2: direct 2-arg builtin fusion in {@code case Apply}, both when the pending second
   * argument is a leaf (fused in place) and when it is not (rewired to {@code FK_BUILTIN2_ARG}).
   */
  @Test
  void directBuiltin2FusionInCaseApply() {
    UplcAst.Term leaf = parseValidator("[[(builtin addInteger) (con integer 40)] (con integer 2)]");
    assertFusionSweep("caseFusionLeaf", leaf);
    Probe leafProbe = runFastFusion(leaf, null);
    assertTrue(leafProbe.ok(), "caseFusionLeaf must succeed: " + leafProbe.failure());
    assertEquals("Con(IntegerValue[value=42])", leafProbe.canon());

    UplcAst.Term nonLeaf =
        parseValidator("[[(builtin addInteger) (con integer 1)] [(lam x x) (con integer 2)]]");
    assertFusionSweep("caseFusionNonLeaf", nonLeaf);
    Probe nonLeafProbe = runFastFusion(nonLeaf, null);
    assertTrue(nonLeafProbe.ok(), "caseFusionNonLeaf must succeed: " + nonLeafProbe.failure());
    assertEquals("Con(IntegerValue[value=3])", nonLeafProbe.canon());

    UplcAst.Term forcedHead =
        parseValidator("[[(force (builtin mkCons)) (con integer 1)] (con (list integer) [])]");
    assertFusionSweep("caseFusionMkCons", forcedHead);
    Probe forcedProbe = runFastFusion(forcedHead, null);
    assertTrue(forcedProbe.ok(), "caseFusionMkCons must succeed: " + forcedProbe.failure());
    CekMachine.CekValue forcedValue =
        CekMachine.evaluateWithinBudget(forcedHead, new CostModel(), PARAMS).value();
    assertInstanceOf(CekMachine.CekValue.Con.class, forcedValue);
    assertInstanceOf(
        UplcAst.Const.ProtoList.class, ((CekMachine.CekValue.Con) forcedValue).value());
    UplcAst.Const.ProtoList forcedList =
        (UplcAst.Const.ProtoList) ((CekMachine.CekValue.Con) forcedValue).value();
    assertEquals(1, forcedList.elements().size());
    assertInstanceOf(UplcAst.Const.IntegerValue.class, forcedList.elements().get(0));
    assertEquals(
        BigInteger.ONE, ((UplcAst.Const.IntegerValue) forcedList.elements().get(0)).value());
  }

  /**
   * Slice 5.3: {@code DroppedHeadList.tailProto} caches the tail {@code ProtoList} across both
   * {@code DATA} and {@code PAIR_OF_DATA} spines, and the cached (possibly emptied) tails keep
   * their element type so {@code mkCons} still checks its head.
   */
  @Test
  void droppedHeadListTailProtoCaching() {
    // DATA spine via unListData (the decoder wraps roots for tail caching).
    UplcAst.Const decoded = BuiltinData.unListData(List.of(dataConst("(List [I 1, I 2, I 3])")));
    UplcAst.Const tail1 =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.TAIL_LIST, List.of(decoded));
    UplcAst.Const tail1Again =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.TAIL_LIST, List.of(decoded));
    assertSame(tail1, tail1Again, "tailList must return the cached tail ProtoList");
    UplcAst.Const tail2 =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.TAIL_LIST, List.of(tail1));
    UplcAst.Const tail2Again =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.TAIL_LIST, List.of(tail1));
    assertSame(tail2, tail2Again, "second tail must also be cached");
    UplcAst.Const tail3 =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.TAIL_LIST, List.of(tail2));
    assertSame(BuiltinData.NIL_DATA, tail3, "emptied DATA tail must be the shared NIL_DATA");
    // Type preservation: consing Data onto the emptied tail succeeds, an Integer fails.
    UplcAst.Const rebuilt =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.MK_CONS, List.of(dataConst("(I 9)"), tail3));
    assertEquals(1, ((UplcAst.Const.ProtoList) rebuilt).elements().size());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.MK_CONS, List.of(intConst(1), tail3)));

    // PAIR_OF_DATA spine via unMapData.
    UplcAst.Const d1 = dataConst("(I 1)");
    UplcAst.Const d2 = dataConst("(I 2)");
    UplcAst.Const d3 = dataConst("(I 3)");
    UplcAst.Const d4 = dataConst("(I 4)");
    UplcAst.Const p1 =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.MK_PAIR_DATA, List.of(d1, d2));
    UplcAst.Const p2 =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.MK_PAIR_DATA, List.of(d3, d4));
    UplcAst.Const pairList = new UplcAst.Const.ProtoList(BuiltinData.PAIR_OF_DATA, List.of(p1, p2));
    UplcAst.Const mapData = BuiltinData.mapData(List.of(pairList));
    UplcAst.Const decodedPairs = BuiltinData.unMapData(List.of(mapData));
    UplcAst.Const ptail1 =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.TAIL_LIST, List.of(decodedPairs));
    UplcAst.Const ptail1Again =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.TAIL_LIST, List.of(decodedPairs));
    assertSame(ptail1, ptail1Again, "pair tailList must return the cached tail ProtoList");
    UplcAst.Const ptail2 =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.TAIL_LIST, List.of(ptail1));
    assertSame(
        BuiltinData.NIL_PAIR_DATA, ptail2, "emptied pair tail must be the shared NIL_PAIR_DATA");
    // Type preservation across the pair spine too.
    UplcAst.Const rebuiltPairs =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.MK_CONS, List.of(p1, ptail2));
    assertEquals(1, ((UplcAst.Const.ProtoList) rebuiltPairs).elements().size());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            Builtins.evaluateBuiltin(
                UplcAst.BuiltinFunction.MK_CONS, List.of(intConst(1), ptail2)));
  }

  /** Slice 5.4: {@code CekValue.Con.of} caches bounded constants by identity. */
  @Test
  void conOfIdentityCaching() {
    // Small DataValue: same instance in, same wrapper out.
    UplcAst.Const dv = dataConst("(I 1)");
    assertSame(
        CekMachine.CekValue.Con.of(dv),
        CekMachine.CekValue.Con.of(dv),
        "bounded DataValue must hit the identity cache");

    // In-range integers still use the int cache.
    assertSame(
        CekMachine.CekValue.Con.of(intConst(7)),
        CekMachine.CekValue.Con.of(intConst(7)),
        "cached integers must stay identical");

    // Out-of-range integers bypass the identity cache: the same instance maps to a fresh
    // wrapper every time (they never share the small-int cache entries either).
    UplcAst.Const big = new UplcAst.Const.IntegerValue(BigInteger.ONE.shiftLeft(100));
    assertNotSame(
        CekMachine.CekValue.Con.of(big),
        CekMachine.CekValue.Con.of(big),
        "out-of-range integers must not hit the identity cache");

    // Small bytestrings cache; oversized ones do not.
    UplcAst.Const bs = new UplcAst.Const.ByteStringValue(new byte[] {1, 2, 3});
    assertSame(
        CekMachine.CekValue.Con.of(bs), CekMachine.CekValue.Con.of(bs), "small bytes must cache");
    UplcAst.Const bigBs = new UplcAst.Const.ByteStringValue(new byte[257]);
    assertNotSame(
        CekMachine.CekValue.Con.of(bigBs),
        CekMachine.CekValue.Con.of(bigBs),
        "oversized bytes must not cache");

    // Bounded ProtoLists cache; ConsList-backed ones do not.
    UplcAst.Const decoded = BuiltinData.unListData(List.of(dataConst("(List [I 1])")));
    assertSame(
        CekMachine.CekValue.Con.of(decoded),
        CekMachine.CekValue.Con.of(decoded),
        "bounded ProtoList must cache");
    UplcAst.Const consed =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.MK_CONS, List.of(dv, BuiltinData.mkNilData(List.of(unit()))));
    assertNotSame(
        CekMachine.CekValue.Con.of(consed),
        CekMachine.CekValue.Con.of(consed),
        "ConsList-backed ProtoList must not cache");

    // ProtoPairs cache unless their second element is a wide or cons-backed list.
    UplcAst.Const pair =
        Builtins.evaluateBuiltin(UplcAst.BuiltinFunction.MK_PAIR_DATA, List.of(dv, dv));
    assertSame(
        CekMachine.CekValue.Con.of(pair),
        CekMachine.CekValue.Con.of(pair),
        "small ProtoPair must cache");
    UplcAst.Const widePair = new UplcAst.Const.ProtoPair(dv, consed);
    assertNotSame(
        CekMachine.CekValue.Con.of(widePair),
        CekMachine.CekValue.Con.of(widePair),
        "ProtoPair over a cons-backed list must not cache");

    // Short strings cache; long ones do not.
    UplcAst.Const shortString = new UplcAst.Const.StringValue("hi");
    assertSame(
        CekMachine.CekValue.Con.of(shortString),
        CekMachine.CekValue.Con.of(shortString),
        "short strings must cache");
    UplcAst.Const longString = new UplcAst.Const.StringValue("x".repeat(257));
    assertNotSame(
        CekMachine.CekValue.Con.of(longString),
        CekMachine.CekValue.Con.of(longString),
        "long strings must not cache");
  }
}
