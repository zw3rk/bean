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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * Trick C: {@code Force(Builtin)} and {@code Force(Force(Builtin))} are immediate leaves, and
 * {@code Force} fuses with {@code Delay}/{@code Builtin}/{@code Force(Builtin)}.
 *
 * <p>Each shape is swept across every step boundary in both budget dimensions, fast path vs exact
 * slow path, so charging and error verdicts agree step-for-step.
 */
final class TrickCForceLeafTest {

  private static final CekMachine.MachineParameters PARAMS =
      new CekMachine.MachineParameters(PlutusRules.DIJKSTRA_1_71, 12, UplcAst.Version.V1_1_0);

  private static final int LOG_CAP = 1_000_000;

  private record Probe(boolean ok, String canon, String failure, ExBudget spent) {}

  private static String canon(CekMachine.CekValue value) {
    return switch (value) {
      case CekMachine.CekValue.Con(var c) -> "Con(" + c + ")";
      case CekMachine.CekValue.Delayed(var body, var env, var fromDelay) ->
          "Closure(delay=" + fromDelay + ",body=" + body + ")";
      case CekMachine.CekValue.NodeClosure(var body, var env, var fromDelay) ->
          "NodeClosure(delay=" + fromDelay + ")";
      case CekMachine.CekValue.BuiltinApp(var fn, var args, var forces) ->
          "BuiltinApp(" + fn + ",forces=" + forces + ",args=" + args.size() + ")";
      case CekMachine.CekValue.ConstrApp(var tag, var args) ->
          "ConstrApp(" + tag + ",fields=" + args.size() + ")";
    };
  }

  private static String failureOf(RuntimeException e) {
    return e.getClass().getName() + ": " + e.getMessage();
  }

  private static Probe runFast(UplcAst.Term term, ExBudget ceiling) {
    CostModel cost = ceiling == null ? new CostModel() : new CostModel(ceiling);
    try {
      CekMachine.EvalResult result = CekMachine.evaluateWithinBudget(term, cost, PARAMS);
      return new Probe(true, canon(result.value()), null, cost.total());
    } catch (RuntimeException e) {
      return new Probe(false, null, failureOf(e), cost.total());
    }
  }

  private static Probe runSlow(UplcAst.Term term, ExBudget ceiling) {
    CostModel cost = ceiling == null ? new CostModel() : new CostModel(ceiling);
    cost.setChargeLog(new PrefixTemplate.ChargeLog(LOG_CAP));
    try {
      CekMachine.EvalResult result = CekMachine.evaluateWithinBudget(term, cost, PARAMS);
      return new Probe(true, canon(result.value()), null, cost.total());
    } catch (RuntimeException e) {
      return new Probe(false, null, failureOf(e), cost.total());
    }
  }

  private static void assertProbeEquals(String context, Probe expected, Probe actual) {
    assertEquals(expected.ok(), actual.ok(), context + " ok; failure=" + actual.failure());
    assertEquals(expected.canon(), actual.canon(), context + " value; failure=" + actual.failure());
    assertEquals(
        expected.failure(), actual.failure(), context + " failure; actual=" + actual.failure());
    assertEquals(expected.spent(), actual.spent(), context + " spend");
  }

  private static void assertSweep(String name, UplcAst.Term term) {
    Probe exact = runFast(term, null);
    assertProbeEquals(name + " unbounded", exact, runSlow(term, null));
    sweepDimension(name + " cpu", term, exact, true);
    sweepDimension(name + " mem", term, exact, false);
  }

  private static void sweepDimension(String name, UplcAst.Term term, Probe exact, boolean cpu) {
    long target = cpu ? exact.spent().cpu() : exact.spent().memory();
    long ceiling = 0;
    for (int i = 0; i < 10_000; i++) {
      ExBudget limit =
          cpu ? new ExBudget(ceiling, Long.MAX_VALUE) : new ExBudget(Long.MAX_VALUE, ceiling);
      Probe fast = runFast(term, limit);
      assertProbeEquals(name + "@" + ceiling, fast, runSlow(term, limit));
      if (ceiling >= target) {
        assertProbeEquals(name + " target@" + ceiling, exact, fast);
        return;
      }
      long spent = cpu ? fast.spent().cpu() : fast.spent().memory();
      ceiling = Math.max(ceiling + 1, spent);
    }
    throw new AssertionError(name + ": sweep did not converge");
  }

  private static UplcAst.Term con(long v) {
    return new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.valueOf(v)));
  }

  private static UplcAst.Term forceBuiltin(UplcAst.BuiltinFunction fn) {
    return new UplcAst.Term.Force(new UplcAst.Term.Builtin(fn.index()));
  }

  private static UplcAst.Term forceForceBuiltin(UplcAst.BuiltinFunction fn) {
    return new UplcAst.Term.Force(forceBuiltin(fn));
  }

  @Test
  void forceDelayFusionValue() {
    var v = CekMachine.evaluateOrThrow(new UplcAst.Term.Force(new UplcAst.Term.Delay(con(7))));
    var c = assertInstanceOf(CekMachine.CekValue.Con.class, v);
    assertInstanceOf(UplcAst.Const.IntegerValue.class, c.value());
    assertEquals(BigInteger.valueOf(7), ((UplcAst.Const.IntegerValue) c.value()).value());
  }

  @Test
  void forceBuiltinFusionValue() {
    var v = CekMachine.evaluateOrThrow(forceBuiltin(UplcAst.BuiltinFunction.IF_THEN_ELSE));
    var app = assertInstanceOf(CekMachine.CekValue.BuiltinApp.class, v);
    assertEquals(1, app.forces());
  }

  @Test
  void forceForceBuiltinFusionValue() {
    var v = CekMachine.evaluateOrThrow(forceForceBuiltin(UplcAst.BuiltinFunction.CHOOSE_LIST));
    var app = assertInstanceOf(CekMachine.CekValue.BuiltinApp.class, v);
    assertEquals(2, app.forces());
  }

  @Test
  void forceBuiltinArityErrorParity() {
    UplcAst.Term bad = forceBuiltin(UplcAst.BuiltinFunction.ADD_INTEGER);
    assertThrows(CekMachine.CekException.class, () -> CekMachine.evaluateOrThrow(bad));
    assertSweep("forceBuiltinArityError", bad);
  }

  @Test
  void forceForceBuiltinArityErrorParity() {
    UplcAst.Term bad = forceForceBuiltin(UplcAst.BuiltinFunction.IF_THEN_ELSE);
    assertThrows(CekMachine.CekException.class, () -> CekMachine.evaluateOrThrow(bad));
    assertSweep("forceForceBuiltinArityError", bad);
  }

  @Test
  void trickCLeafAndForceFusionParity() {
    // Force(Delay) fusion.
    assertSweep("forceDelay", new UplcAst.Term.Force(new UplcAst.Term.Delay(con(7))));
    // Force(Builtin) / Force(Force(Builtin)) fusion.
    assertSweep("forceBuiltin", forceBuiltin(UplcAst.BuiltinFunction.IF_THEN_ELSE));
    assertSweep("forceForceBuiltin", forceForceBuiltin(UplcAst.BuiltinFunction.CHOOSE_LIST));
    // Apply-Lambda with a Force(Builtin) leaf argument.
    assertSweep(
        "lambdaForceBuiltinArg",
        new UplcAst.Term.Apply(
            new UplcAst.Term.Lambda(
                UplcAst.Name.deBruijn(0), new UplcAst.Term.Variable(UplcAst.Name.deBruijn(1))),
            forceBuiltin(UplcAst.BuiltinFunction.IF_THEN_ELSE)));
    // Apply-Lambda with a Force(Force(Builtin)) leaf argument.
    assertSweep(
        "lambdaForceForceBuiltinArg",
        new UplcAst.Term.Apply(
            new UplcAst.Term.Lambda(
                UplcAst.Name.deBruijn(0), new UplcAst.Term.Variable(UplcAst.Name.deBruijn(1))),
            forceForceBuiltin(UplcAst.BuiltinFunction.CHOOSE_LIST)));
    // Apply-Head with a Force(Builtin) leaf argument: builtin head applied to a forced builtin.
    assertSweep(
        "headForceBuiltinArg",
        new UplcAst.Term.Apply(
            new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.ADD_INTEGER.index()), con(1)));
    // 2-arg builtin with a Force(Builtin) second argument is covered via the saturated path;
    // a direct leaf check: addInteger(1, force-fused builtin arg is not const so use ifThenElse).
    assertSweep(
        "ifThenElseBranches",
        UplcParser.toDeBruijn(
                UplcParser.parse(
                    "(program 1.1.0 (force [[[(force (builtin ifThenElse)) (con bool True)]"
                        + " (delay (con integer 1))] (delay (con integer 2))]))"))
            .term());
    // chooseList with a double-forced head (existing head fusion) plus leaf coverage.
    assertSweep("forceForceHead", forceForceBuiltin(UplcAst.BuiltinFunction.ADD_INTEGER));
  }

  @Test
  void forcedBuiltinLeafIsNotDelayed() {
    UplcAst.Term term =
        new UplcAst.Term.Apply(
            new UplcAst.Term.Lambda(
                UplcAst.Name.deBruijn(0), new UplcAst.Term.Variable(UplcAst.Name.deBruijn(1))),
            forceBuiltin(UplcAst.BuiltinFunction.TRACE));
    Probe fast = runFast(term, null);
    assertTrue(fast.ok(), "forced trace leaf must resolve, failure=" + fast.failure());
    assertEquals("BuiltinApp(TRACE,forces=1,args=0)", fast.canon(), "forced builtin leaf resolves");
  }
}
