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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Differential oracle for the CEK stepper: drives {@link CekMachine#step} directly (the reference
 * loop) and cross-checks it against the production entries ({@link CekMachine#evaluate}, {@link
 * CekMachine#evaluateWithBudget}, {@link CekMachine#evaluateWithinBudget}) across all nine term
 * constructors, builtins with 0/1/2 forces, deep de Bruijn indices, and exact-boundary budgets. Any
 * drift between the stepper and the driver — or between the per-arm static step kinds and the
 * charged tables — fails here.
 */
final class ReferenceCekMachineTest {

  // ── term builders (de Bruijn form) ──────────────────────────────────────

  private static UplcAst.Term conInt(long v) {
    return new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.valueOf(v)));
  }

  private static UplcAst.Term conBool(boolean v) {
    return new UplcAst.Term.Constant(new UplcAst.Const.BoolValue(v));
  }

  private static UplcAst.Term lam(UplcAst.Term body) {
    return new UplcAst.Term.Lambda(UplcAst.Name.text("x"), body);
  }

  private static UplcAst.Term var(int idx) {
    return new UplcAst.Term.Variable(UplcAst.Name.deBruijn(idx));
  }

  private static UplcAst.Term app(UplcAst.Term fun, UplcAst.Term arg) {
    return new UplcAst.Term.Apply(fun, arg);
  }

  private static UplcAst.Term builtin(int index) {
    return new UplcAst.Term.Builtin(index);
  }

  private static UplcAst.Term force(UplcAst.Term body) {
    return new UplcAst.Term.Force(body);
  }

  private static UplcAst.Term delay(UplcAst.Term body) {
    return new UplcAst.Term.Delay(body);
  }

  /** {@code addInteger 1 2} — a 0-force, 2-argument builtin application. */
  private static UplcAst.Term add() {
    return app(app(builtin(0), conInt(1)), conInt(2));
  }

  /** {@code (force ifThenElse) true 1 2} — a 1-force, 3-argument builtin application. */
  private static UplcAst.Term ifThenElse() {
    return app(app(app(force(builtin(26)), conBool(true)), conInt(1)), conInt(2));
  }

  /** {@code (force (force fstPair)) (pair 1 2)} — a 2-force, 1-argument builtin application. */
  private static UplcAst.Term fstPair() {
    UplcAst.Const pair =
        new UplcAst.Const.ProtoPair(
            new UplcAst.Const.IntegerValue(BigInteger.ONE),
            new UplcAst.Const.IntegerValue(BigInteger.TWO));
    return app(force(force(builtin(29))), new UplcAst.Term.Constant(pair));
  }

  /** {@code lengthOfByteString #(010203)} — a 1-argument builtin application. */
  private static UplcAst.Term lengthOfByteString() {
    return app(
        builtin(13),
        new UplcAst.Term.Constant(new UplcAst.Const.ByteStringValue(new byte[] {1, 2, 3})));
  }

  /** {@code case (constr 0 []) of [0 -> 7]} — a succeeding case on an empty constructor. */
  private static UplcAst.Term caseOk() {
    return new UplcAst.Term.Case(
        new UplcAst.Term.Constr(BigInteger.ZERO, List.of()),
        List.of(new UplcAst.Term.Branch(0, List.of(), conInt(7))));
  }

  /** {@code case (constr 1 []) of [0 -> 7]} — no branch matches: an evaluation error. */
  private static UplcAst.Term caseMissing() {
    return new UplcAst.Term.Case(
        new UplcAst.Term.Constr(BigInteger.ONE, List.of()),
        List.of(new UplcAst.Term.Branch(0, List.of(), conInt(7))));
  }

  /** 105 nested lambdas around variable 101 — exercises the deep de Bruijn lookup walk. */
  private static UplcAst.Term deepVar() {
    UplcAst.Term t = var(101);
    for (int i = 0; i < 105; i++) {
      t = lam(t);
    }
    return t;
  }

  // ── reference driver ────────────────────────────────────────────────────

  /**
   * The independent reference loop over {@link CekMachine#step}: same terminal handling as the
   * production driver (halt value with the ill-formed-builtin backstop, error state to {@link
   * CekMachine.CekException}).
   */
  private static CekMachine.CekValue drive(CekMachine.CekState state, CostModel cost) {
    var stack = new ArrayList<CekMachine.CekFrame>();
    while (true) {
      state = CekMachine.step(state, stack, cost, null);
      if (state instanceof CekMachine.CekState.Halted(var result)) {
        if (result instanceof CekMachine.CekValue.BuiltinApp(var b, var args, var f)) {
          int req = CekMachine.requiredForceCount(b);
          if (f > req || (!args.isEmpty() && f < req)) {
            throw new CekMachine.CekException(
                "Builtin "
                    + b.name()
                    + " requires "
                    + req
                    + " force(s) but got "
                    + f
                    + " with "
                    + args.size()
                    + " arg(s)");
          }
        }
        return result;
      }
      if (state instanceof CekMachine.CekState.Error(var message)) {
        throw new CekMachine.CekException(message);
      }
    }
  }

  private static CekMachine.CekValue drive(UplcAst.Term term, CostModel cost) {
    return drive(new CekMachine.CekState.Computing(term, CekMachine.CekEnvironment.EMPTY), cost);
  }

  /** Diverse corpus covering every evaluation path the stepper implements. */
  private static List<UplcAst.Term> corpus() {
    return List.of(
        conInt(42),
        app(lam(var(1)), conInt(1)),
        force(delay(conInt(1))),
        add(),
        ifThenElse(),
        fstPair(),
        lengthOfByteString(),
        new UplcAst.Term.Constr(BigInteger.ZERO, List.of()),
        new UplcAst.Term.Constr(BigInteger.ONE, List.of(conInt(10), conInt(20))),
        caseOk(),
        deepVar());
  }

  // ── step-kind mapping ───────────────────────────────────────────────────

  @Test
  @DisplayName("stepKind maps every term constructor to its canonical kind")
  void stepKindCoversAllConstructors() {
    assertEquals(0, CekMachine.stepKind(var(1)));
    assertEquals(1, CekMachine.stepKind(lam(conInt(1))));
    assertEquals(2, CekMachine.stepKind(app(conInt(1), conInt(2))));
    assertEquals(3, CekMachine.stepKind(conInt(1)));
    assertEquals(4, CekMachine.stepKind(builtin(0)));
    assertEquals(5, CekMachine.stepKind(delay(conInt(1))));
    assertEquals(6, CekMachine.stepKind(force(conInt(1))));
    assertEquals(7, CekMachine.stepKind(new UplcAst.Term.Constr(BigInteger.ZERO, List.of())));
    assertEquals(8, CekMachine.stepKind(new UplcAst.Term.Case(conInt(0), List.of())));
    assertEquals(9, CekMachine.stepKind(new UplcAst.Term.Error()));
    // The named constants agree with the mapping.
    assertEquals(0, CostModel.STEP_VAR);
    assertEquals(1, CostModel.STEP_LAMBDA);
    assertEquals(2, CostModel.STEP_APPLY);
    assertEquals(3, CostModel.STEP_CONSTANT);
    assertEquals(4, CostModel.STEP_BUILTIN);
    assertEquals(5, CostModel.STEP_DELAY);
    assertEquals(6, CostModel.STEP_FORCE);
    assertEquals(7, CostModel.STEP_CONSTR);
    assertEquals(8, CostModel.STEP_CASE);
    assertEquals(9, CostModel.STEP_ERROR);
  }

  // ── driver vs production ───────────────────────────────────────────────

  @Test
  @DisplayName("Reference driver and evaluate agree on every corpus value")
  void driverMatchesEvaluate() {
    for (UplcAst.Term term : corpus()) {
      assertEquals(CekMachine.evaluate(term), drive(term, null), "term: " + term);
    }
  }

  @Test
  @DisplayName("Reference driver and evaluateWithBudget agree on value and budget")
  void driverMatchesEvaluateWithBudget() {
    for (UplcAst.Term term : corpus()) {
      CekMachine.EvalResult expected = CekMachine.evaluateWithBudget(term);
      CostModel cost = new CostModel();
      cost.chargeStartup();
      CekMachine.CekValue value = drive(term, cost);
      assertEquals(expected.value(), value, "value, term: " + term);
      assertEquals(expected.budget(), cost.total(), "budget, term: " + term);
    }
  }

  @Test
  @DisplayName("Restricting mode with a huge limit matches counting mode exactly")
  void restrictingMatchesCounting() {
    for (UplcAst.Term term : corpus()) {
      CekMachine.EvalResult counted = CekMachine.evaluateWithBudget(term);
      CekMachine.EvalResult restricted =
          CekMachine.evaluateWithinBudget(
              term, new CostModel(new ExBudget(Long.MAX_VALUE / 2, Long.MAX_VALUE / 2)));
      assertEquals(counted, restricted, "term: " + term);
    }
  }

  // ── boundary budgets ────────────────────────────────────────────────────

  @Test
  @DisplayName("Exact budget succeeds; one unit less on either axis exhausts")
  void exactBudgetBoundary() {
    CekMachine.EvalResult counted = CekMachine.evaluateWithBudget(add());
    CekMachine.EvalResult atExact =
        CekMachine.evaluateWithinBudget(
            add(), new CostModel(new ExBudget(counted.budget().cpu(), counted.budget().memory())));
    assertEquals(counted, atExact);
    assertThrows(
        CostModel.BudgetExhausted.class,
        () ->
            CekMachine.evaluateWithinBudget(
                add(),
                new CostModel(
                    new ExBudget(counted.budget().cpu() - 1, counted.budget().memory()))));
    assertThrows(
        CostModel.BudgetExhausted.class,
        () ->
            CekMachine.evaluateWithinBudget(
                add(),
                new CostModel(
                    new ExBudget(counted.budget().cpu(), counted.budget().memory() - 1))));
  }

  // ── error paths ─────────────────────────────────────────────────────────

  @Test
  @DisplayName("Error term and case miss throw the same CekException on both paths")
  void errorPathsMatch() {
    for (UplcAst.Term term : List.of(new UplcAst.Term.Error(), caseMissing(), var(5))) {
      CekMachine.CekException a =
          assertThrows(CekMachine.CekException.class, () -> CekMachine.evaluate(term));
      CekMachine.CekException b =
          assertThrows(CekMachine.CekException.class, () -> drive(term, null));
      assertEquals(a.getMessage(), b.getMessage(), "term: " + term);
    }
  }

  // ── budget goldens ──────────────────────────────────────────────────────

  @Test
  @DisplayName("Step-table charges match the established budget goldens")
  void budgetGoldens() {
    assertEquals(new ExBudget(16100, 200), CekMachine.evaluateWithBudget(conInt(42)).budget());
    assertEquals(
        new ExBudget(64100, 500),
        CekMachine.evaluateWithBudget(app(lam(var(1)), conInt(1))).budget());
    assertEquals(
        new ExBudget(48100, 400), CekMachine.evaluateWithBudget(force(delay(conInt(1)))).budget());
    assertEquals(new ExBudget(181308, 602), CekMachine.evaluateWithBudget(add()).budget());
  }

  @Test
  @DisplayName("Halted builtin backstop is unreachable on saturated applications")
  void saturatedBuiltinsHaltClean() {
    for (UplcAst.Term term : List.of(add(), ifThenElse(), fstPair(), lengthOfByteString())) {
      var value = CekMachine.evaluate(term);
      assertTrue(value instanceof CekMachine.CekValue.Con, "saturated builtin, term: " + term);
    }
  }
}
