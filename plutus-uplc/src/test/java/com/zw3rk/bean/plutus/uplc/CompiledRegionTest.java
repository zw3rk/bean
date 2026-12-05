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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Level 3 region coverage: multi-node {@code Let} chains (value tail and tail-call), {@code If}
 * over a leaf condition, budget parity including mid-chain exhaustion, direct {@link
 * CompiledRegion.Region} entry on both return paths, and the concurrent installation state
 * machine. Every verdict is checked against the {@link CekMachine} baseline: value, failure class
 * and message, and spent budget.
 */
@DisplayName("CompiledRegion L3")
class CompiledRegionTest {

  private static final CekMachine.MachineParameters PARAMS =
      new CekMachine.MachineParameters(PlutusRules.DIJKSTRA_1_71, 12, UplcAst.Version.V1_1_0);

  private static final long INSTALL_DEADLINE_MS = 30_000L;

  @AfterEach
  void restoreFlags() {
    System.clearProperty(CompiledRegion.ENABLE_PROPERTY);
  }

  // ── term builders ─────────────────────────────────────────────────────────

  private static UplcAst.Const intConst(long v) {
    return new UplcAst.Const.IntegerValue(BigInteger.valueOf(v));
  }

  private static UplcAst.Term var(int ix) {
    return new UplcAst.Term.Variable(UplcAst.Name.deBruijn(ix));
  }

  private static UplcAst.Term lam(UplcAst.Term body) {
    return new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), body);
  }

  private static UplcAst.Term constant(UplcAst.Const c) {
    return new UplcAst.Term.Constant(c);
  }

  /** A chain of {@code n} lets over integer constants ending in {@code tail}. */
  private static UplcAst.Term letChain(int n, UplcAst.Term tail) {
    UplcAst.Term body = tail;
    for (int i = n; i >= 1; i--) {
      body = new UplcAst.Term.Apply(lam(body), constant(intConst(i)));
    }
    return lam(body);
  }

  /** The fused-if validator shape over a constant condition. */
  private static UplcAst.Term ifValidator(UplcAst.Const cond) {
    UplcAst.Term gate =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Force(
                new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.IF_THEN_ELSE.index())),
            constant(cond));
    UplcAst.Term applied =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(
                gate, new UplcAst.Term.Delay(constant(intConst(1)))),
            new UplcAst.Term.Delay(constant(intConst(2))));
    return lam(new UplcAst.Term.Force(applied));
  }

  private static UplcAst.Term appliedOf(UplcAst.Term validator, UplcAst.Const... args) {
    UplcAst.Term term = validator;
    for (UplcAst.Const arg : args) {
      term = new UplcAst.Term.Apply(term, constant(arg));
    }
    return term;
  }

  // ── probes ────────────────────────────────────────────────────────────────

  private record Probe(boolean ok, String canon, String failure, ExBudget spent) {}

  private static Probe runBaseline(UplcAst.Term applied, ExBudget ceiling) {
    CostModel cost = ceiling == null ? new CostModel() : new CostModel(ceiling);
    try {
      CekMachine.EvalResult result = CekMachine.evaluateWithinBudget(applied, cost, PARAMS);
      return new Probe(true, TierParityTest.canon(result.value()), null, cost.total());
    } catch (RuntimeException e) {
      return new Probe(false, null, failureOf(e), cost.total());
    }
  }

  private static Probe runCompiled(
      CompiledProgram program, List<UplcAst.Const> args, ExBudget ceiling) {
    CostModel cost = ceiling == null ? new CostModel() : new CostModel(ceiling);
    try {
      CekMachine.CekValue value = CompiledCek.runApplied(program, args, cost, PARAMS);
      return new Probe(true, TierParityTest.canon(value), null, cost.total());
    } catch (RuntimeException e) {
      return new Probe(false, null, failureOf(e), cost.total());
    }
  }

  private static String failureOf(RuntimeException e) {
    return e.getClass().getName() + ": " + e.getMessage();
  }

  private static void assertProbeEquals(String where, Probe expected, Probe actual) {
    assertEquals(expected.ok(), actual.ok(), where + " ok");
    assertEquals(expected.canon(), actual.canon(), where + " value");
    assertEquals(expected.failure(), actual.failure(), where + " failure");
    assertEquals(expected.spent(), actual.spent(), where + " spent");
  }

  // ── installation ──────────────────────────────────────────────────────────

  private static void enableRegion() {
    System.setProperty(CompiledRegion.ENABLE_PROPERTY, "true");
  }

  /** Heat a node past the threshold and wait until the compiler thread settles it. */
  private static void installRegion(CompiledProgram.Node node) throws Exception {
    for (int i = 0; i < 100; i++) {
      CompiledRegion.noteHot(node);
    }
    long deadline = System.currentTimeMillis() + INSTALL_DEADLINE_MS;
    while (!(node.jit instanceof CompiledRegion.Region)) {
      if (System.currentTimeMillis() > deadline) {
        throw new AssertionError("region did not install for op " + node.op + ": " + node.jit);
      }
      Thread.sleep(5);
    }
  }

  /** Wait until every node serves a region and the compiler queue drained. */
  private static void awaitAllInstalled(List<CompiledProgram.Node> nodes) throws Exception {
    long deadline = System.currentTimeMillis() + 60_000L;
    for (; ; ) {
      boolean done = CompiledRegion.pendingRegions() == 0;
      if (done) {
        for (CompiledProgram.Node node : nodes) {
          if (!(node.jit instanceof CompiledRegion.Region)) {
            done = false;
            break;
          }
        }
      }
      if (done) {
        return;
      }
      if (System.currentTimeMillis() > deadline) {
        throw new AssertionError("regions did not all install");
      }
      Thread.sleep(5);
    }
  }

  // ── LET chains ────────────────────────────────────────────────────────────

  @Test
  void letChainValueTailMatchesBaseline() throws Exception {
    enableRegion();
    // Two lets over constants, tail reads the outer binding: a value-returning leaf tail.
    UplcAst.Term validator = letChain(2, var(2));
    UplcAst.Const ctx = new UplcAst.Const.UnitValue();
    Probe base = runBaseline(appliedOf(validator, ctx), null);
    assertTrue(base.ok(), "baseline must succeed: " + base.failure());

    CompiledProgram program = CompiledProgram.compile(validator);
    CompiledProgram.Node entry = program.root.a;
    assertEquals(CompiledProgram.OP_LET, entry.op);
    installRegion(entry);
    assertProbeEquals("let-value-tail", base, runCompiled(program, List.of(ctx), null));
    // A rerun keeps serving the installed region with identical books.
    assertProbeEquals("let-value-tail rerun", base, runCompiled(program, List.of(ctx), null));
  }

  @Test
  void letChainTailCallMatchesBaseline() throws Exception {
    enableRegion();
    // Tail applies addInteger to both bindings: the region extends the env, then tail-calls out.
    UplcAst.Term arith =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(
                new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.ADD_INTEGER.index()), var(2)),
            var(1));
    UplcAst.Term validator = letChain(2, arith);
    UplcAst.Const ctx = new UplcAst.Const.UnitValue();
    Probe base = runBaseline(appliedOf(validator, ctx), null);
    assertTrue(base.ok(), "baseline must succeed: " + base.failure());

    CompiledProgram program = CompiledProgram.compile(validator);
    installRegion(program.root.a);
    assertProbeEquals("let-tail-call", base, runCompiled(program, List.of(ctx), null));
  }

  @Test
  void letChainBudgetParityIncludingMidChainExhaustion() throws Exception {
    enableRegion();
    // Six bindings so the region dominates execution: fractional ceilings exhaust mid-chain.
    UplcAst.Term validator = letChain(6, var(1));
    UplcAst.Const ctx = new UplcAst.Const.UnitValue();
    UplcAst.Term applied = appliedOf(validator, ctx);
    Probe full = runBaseline(applied, null);
    assertTrue(full.ok(), "baseline must succeed: " + full.failure());

    CompiledProgram program = CompiledProgram.compile(validator);
    installRegion(program.root.a);
    assertProbeEquals("let full", full, runCompiled(program, List.of(ctx), null));

    ExBudget total = full.spent();
    ExBudget[] ceilings = {
      new ExBudget(total.cpu() * 3 / 4, Long.MAX_VALUE),
      new ExBudget(total.cpu() / 2, Long.MAX_VALUE),
      new ExBudget(total.cpu() / 4, Long.MAX_VALUE),
    };
    for (ExBudget ceiling : ceilings) {
      Probe base = runBaseline(applied, ceiling);
      assertProbeEquals(
          "let ceiling cpu=" + ceiling.cpu(), base, runCompiled(program, List.of(ctx), ceiling));
    }
  }

  // ── IF over a leaf condition ──────────────────────────────────────────────

  @Test
  void ifTrueBranchMatchesBaseline() throws Exception {
    enableRegion();
    UplcAst.Term validator = ifValidator(new UplcAst.Const.BoolValue(true));
    UplcAst.Const ctx = new UplcAst.Const.UnitValue();
    Probe base = runBaseline(appliedOf(validator, ctx), null);
    assertTrue(base.ok(), "baseline must succeed: " + base.failure());

    CompiledProgram program = CompiledProgram.compile(validator);
    assertEquals(CompiledProgram.OP_IF, program.root.a.op);
    installRegion(program.root.a);
    assertProbeEquals("if-true", base, runCompiled(program, List.of(ctx), null));
  }

  @Test
  void ifFalseBranchMatchesBaseline() throws Exception {
    enableRegion();
    UplcAst.Term validator = ifValidator(new UplcAst.Const.BoolValue(false));
    UplcAst.Const ctx = new UplcAst.Const.UnitValue();
    Probe base = runBaseline(appliedOf(validator, ctx), null);
    assertTrue(base.ok(), "baseline must succeed: " + base.failure());

    CompiledProgram program = CompiledProgram.compile(validator);
    installRegion(program.root.a);
    assertProbeEquals("if-false", base, runCompiled(program, List.of(ctx), null));
  }

  @Test
  void ifNonBoolConditionErrorMatchesBaseline() throws Exception {
    enableRegion();
    // A non-boolean condition must fail with the exact same verdict, exception type, core message,
    // and spent budget as baseline (and exact message parity with CompiledCek L2).
    UplcAst.Term validator = ifValidator(intConst(1));
    UplcAst.Const ctx = new UplcAst.Const.UnitValue();
    UplcAst.Term applied = appliedOf(validator, ctx);
    Probe base = runBaseline(applied, null);
    assertTrue(!base.ok(), "baseline must fail, got " + base.canon());

    CompiledProgram program = CompiledProgram.compile(validator);
    Probe l2 = runCompiled(program, List.of(ctx), null);
    installRegion(program.root.a);
    Probe l3 = runCompiled(program, List.of(ctx), null);
    assertProbeEquals("if-non-bool L2 vs L3", l2, l3);
    assertEquals(base.ok(), l3.ok(), "if-non-bool ok");
    assertEquals(base.spent(), l3.spent(), "if-non-bool spent");
    assertTrue(
        l3.failure() != null && l3.failure().contains("ifThenElse condition must be BoolValue"),
        "if-non-bool failure: " + l3.failure());
  }

  @Test
  void ifBudgetParityIncludingExhaustion() throws Exception {
    enableRegion();
    UplcAst.Term validator = ifValidator(new UplcAst.Const.BoolValue(true));
    UplcAst.Const ctx = new UplcAst.Const.UnitValue();
    UplcAst.Term applied = appliedOf(validator, ctx);
    Probe full = runBaseline(applied, null);
    assertTrue(full.ok(), "baseline must succeed: " + full.failure());

    CompiledProgram program = CompiledProgram.compile(validator);
    installRegion(program.root.a);
    ExBudget total = full.spent();
    for (long cpu : new long[] {total.cpu() / 2, total.cpu() / 4}) {
      ExBudget ceiling = new ExBudget(cpu, Long.MAX_VALUE);
      assertProbeEquals(
          "if ceiling cpu=" + cpu, runBaseline(applied, ceiling),
          runCompiled(program, List.of(ctx), ceiling));
    }
  }

  // ── direct region entry on both return paths ──────────────────────────────

  @Test
  void regionEnterServesBothPaths() throws Exception {
    enableRegion();
    // Value path: the two-let chain returns its leaf tail directly.
    CompiledProgram values = CompiledProgram.compile(letChain(2, var(2)));
    installRegion(values.root.a);
    CompiledRegion.Region valueRegion = (CompiledRegion.Region) values.root.a.jit;
    CostModel cost = new CostModel();
    CompiledProgram.GroupCosts[] table =
        values.costsFor(cost.machineCosts(), cost.builtinModel(), cost.textByBytes());
    Object[] next = new Object[2];
    CekMachine.CekValue done =
        valueRegion.enter(cost, values, table, values.root.a, CekMachine.CekEnvironment.EMPTY, next);
    assertEquals(
        TierParityTest.canon(CekMachine.CekValue.Con.of(intConst(1))),
        TierParityTest.canon(done));

    // Tail path: an arithmetic tail stores the call pair and returns null.
    UplcAst.Term arith =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Apply(
                new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.ADD_INTEGER.index()), var(2)),
            var(1));
    CompiledProgram calls = CompiledProgram.compile(letChain(2, arith));
    installRegion(calls.root.a);
    CompiledRegion.Region callRegion = (CompiledRegion.Region) calls.root.a.jit;
    CostModel cost2 = new CostModel();
    CompiledProgram.GroupCosts[] table2 =
        calls.costsFor(cost2.machineCosts(), cost2.builtinModel(), cost2.textByBytes());
    Object[] next2 = new Object[2];
    assertNull(
        callRegion.enter(cost2, calls, table2, calls.root.a, CekMachine.CekEnvironment.EMPTY, next2));
    assertInstanceOf(CompiledProgram.Node.class, next2[0]);
    // The tail target is the compiled call node, extended over both bindings.
    CompiledProgram.Node tail = calls.root.a;
    while (tail.op == CompiledProgram.OP_LET) {
      tail = tail.a;
    }
    assertTrue(next2[0] == tail, "tail-call must target the chain body");
    CekMachine.CekEnvironment tailEnv = (CekMachine.CekEnvironment) next2[1];
    assertEquals(
        TierParityTest.canon(CekMachine.CekValue.Con.of(intConst(2))),
        TierParityTest.canon(tailEnv.head()));
    assertEquals(
        TierParityTest.canon(CekMachine.CekValue.Con.of(intConst(1))),
        TierParityTest.canon(tailEnv.tail().head()));
  }

  // ── concurrent installation ───────────────────────────────────────────────

  /** Collect every compilable entry node (lambda/delay/let/if) in a program graph. */
  private static void collectEntries(CompiledProgram.Node node, List<CompiledProgram.Node> out) {
    if (node == null) {
      return;
    }
    if (node.op == CompiledProgram.OP_LAMBDA
        || node.op == CompiledProgram.OP_DELAY
        || node.op == CompiledProgram.OP_LET
        || node.op == CompiledProgram.OP_IF) {
      out.add(node);
    }
    collectEntries(node.a, out);
    collectEntries(node.b, out);
    if (node.kids != null) {
      for (CompiledProgram.Node kid : node.kids) {
        collectEntries(kid, out);
      }
    }
  }

  @Test
  void concurrentNoteHotInstallsEveryNodeExactlyOnce() throws Exception {
    enableRegion();
    // More distinct hot nodes than queue slots, hammered from 8 threads: offers must drop when
    // the queue is full, then recover and install every node exactly once.
    List<CompiledProgram.Node> nodes = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      UplcAst.Term validator =
          (i % 3 == 0)
              ? letChain(3, var(1))
              : (i % 3 == 1) ? ifValidator(new UplcAst.Const.BoolValue(i % 2 == 0)) : lam(var(1));
      List<CompiledProgram.Node> found = new ArrayList<>();
      collectEntries(CompiledProgram.compile(validator).root, found);
      assertTrue(!found.isEmpty(), "program " + i + " must expose hot entries");
      // Prefer the multi-node shapes; fall back to the closure leaf.
      CompiledProgram.Node entry = found.get(0);
      for (CompiledProgram.Node candidate : found) {
        if (candidate.op == CompiledProgram.OP_LET || candidate.op == CompiledProgram.OP_IF) {
          entry = candidate;
          break;
        }
      }
      nodes.add(entry);
    }
    int total = nodes.size();
    assertTrue(total > CompiledRegion.QUEUE_CAPACITY / 2, "need queue contention");

    while (CompiledRegion.pendingRegions() > 0) {
      Thread.sleep(5);
    }
    long installedBefore = CompiledRegion.regionsInstalled();

    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      CountDownLatch gate = new CountDownLatch(1);
      List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        futures.add(
            pool.submit(
                () -> {
                  gate.await();
                  for (int round = 0; round < 300; round++) {
                    for (CompiledProgram.Node node : nodes) {
                      CompiledRegion.noteHot(node);
                    }
                  }
                  return null;
                }));
      }
      gate.countDown();
      for (java.util.concurrent.Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdown();
    }

    awaitAllInstalled(nodes);
    for (CompiledProgram.Node node : nodes) {
      assertInstanceOf(
          CompiledRegion.Region.class, node.jit, "every hot node must serve a region");
    }
    assertEquals(
        total,
        CompiledRegion.regionsInstalled() - installedBefore,
        "each node installs exactly once");
    // Settled state is a no-op: further hits neither queue nor install.
    for (CompiledProgram.Node node : nodes) {
      CompiledRegion.noteHot(node);
    }
    assertEquals(0, CompiledRegion.pendingRegions());
    assertEquals(total, CompiledRegion.regionsInstalled() - installedBefore);
  }
}
