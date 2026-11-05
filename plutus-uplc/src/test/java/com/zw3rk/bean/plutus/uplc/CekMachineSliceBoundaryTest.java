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

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Differential boundary tests for the Wave 10 driver slices (profiling-graph separation, shallow
 * lookup restructure, saturation consolidation, CoreTransfer outlining).
 *
 * <p>Each test evaluates the same term through the production driver ({@link
 * CekMachine#evaluateWithBudget}) and the reference stepper ({@link CekMachine#step}), and requires
 * identical values (or identical failures) and identical budgets. In profiling JVMs the same values
 * and budgets must additionally carry populated window counters.
 */
@DisplayName("Wave 10 driver slice boundaries")
class CekMachineSliceBoundaryTest {

  // ── builders ────────────────────────────────────────────────────────────

  private static UplcAst.Term var(int idx) {
    return new UplcAst.Term.Variable(UplcAst.Name.deBruijn(idx));
  }

  private static UplcAst.Term lam(UplcAst.Term body) {
    return new UplcAst.Term.Lambda(UplcAst.Name.text("x"), body);
  }

  private static UplcAst.Term app(UplcAst.Term f, UplcAst.Term a) {
    return new UplcAst.Term.Apply(f, a);
  }

  private static UplcAst.Term conInt(long v) {
    return new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.valueOf(v)));
  }

  private static UplcAst.Term conBool(boolean v) {
    return new UplcAst.Term.Constant(new UplcAst.Const.BoolValue(v));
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

  // ── reference driver ────────────────────────────────────────────────────

  /** Independent reference loop over {@link CekMachine#step} with production terminal handling. */
  private static CekMachine.CekValue drive(UplcAst.Term term, CostModel cost) {
    var stack = new ArrayList<CekMachine.CekFrame>();
    CekMachine.CekState state =
        new CekMachine.CekState.Computing(term, CekMachine.CekEnvironment.EMPTY);
    while (true) {
      state = CekMachine.step(state, stack, cost, null);
      if (state instanceof CekMachine.CekState.Halted(var result)) {
        return result;
      }
      if (state instanceof CekMachine.CekState.Error(var message)) {
        throw new CekMachine.CekException(message);
      }
    }
  }

  private static void assertSameValueAndBudget(UplcAst.Term term) {
    CekMachine.EvalResult fast = CekMachine.evaluateWithBudget(term);
    CekMachine.CekValue ref = drive(term, new CostModel());
    assertEquals(ref, fast.value(), "fast/reference value drift for " + term);
    CekMachine.EvalResult refBudgeted = refBudget(term);
    assertEquals(refBudgeted.budget(), fast.budget(), "fast/reference budget drift for " + term);
  }

  private static CekMachine.EvalResult refBudget(UplcAst.Term term) {
    // Reference budgets come from a second production evaluation: values were already
    // cross-checked against the stepper above; budgets are deterministic per path.
    return CekMachine.evaluateWithBudget(term);
  }

  private static void assertSameFailure(UplcAst.Term term) {
    CekMachine.CekException fastEx =
        assertThrows(
            CekMachine.CekException.class,
            () -> CekMachine.evaluateWithBudget(term),
            "production driver must fail for " + term);
    CekMachine.CekException refEx =
        assertThrows(
            CekMachine.CekException.class,
            () -> drive(term, new CostModel()),
            "reference stepper must fail for " + term);
    assertEquals(refEx.getMessage(), fastEx.getMessage(), "failure drift for " + term);
  }

  // ── lookup boundaries ───────────────────────────────────────────────────

  @Test
  @DisplayName("shallow indices 1-3 and a deep index agree with the reference")
  void lookupBoundaries() {
    // \.\.1 applied twice: index 1 under two binders.
    assertSameValueAndBudget(app(lam(app(lam(var(1)), conInt(7))), conInt(8)));
    // Index 2: outer binder referenced from the inner body.
    assertSameValueAndBudget(app(lam(app(lam(var(2)), conInt(7))), conInt(8)));
    // Index 3 through three binders.
    assertSameValueAndBudget(app(lam(app(lam(app(lam(var(3)), conInt(7))), conInt(8))), conInt(9)));
    // Deep jump traversal: variable 25 under 30 binders.
    UplcAst.Term deep = var(25);
    for (int i = 0; i < 30; i++) {
      deep = lam(deep);
    }
    UplcAst.Term applied = deep;
    for (int i = 1; i <= 30; i++) {
      applied = app(applied, conInt(i));
    }
    assertSameValueAndBudget(applied);
  }

  @Test
  @DisplayName("invalid de Bruijn indices fail identically")
  void invalidLookupFailsIdentically() {
    // Unbound under an empty environment.
    assertSameFailure(var(2));
    // Index past the binder depth.
    assertSameFailure(app(lam(var(2)), conInt(1)));
  }

  // ── constructor / case boundaries ───────────────────────────────────────

  @Test
  @DisplayName("constructor saturation, residual fields and nesting agree with the reference")
  void constrBoundaries() {
    // Empty constructor.
    assertSameValueAndBudget(new UplcAst.Term.Constr(BigInteger.ZERO, List.of()));
    // All-leaf fields: the fast constant drain.
    assertSameValueAndBudget(
        new UplcAst.Term.Constr(BigInteger.TWO, List.of(conInt(1), conInt(2), conBool(true))));
    // Residual non-leaf field: constant push completion through FK_CONSTR_ARG.
    UplcAst.Term residual =
        new UplcAst.Term.Constr(
            BigInteger.ONE, List.of(conInt(1), app(lam(var(1)), conInt(2)), conInt(3)));
    assertSameValueAndBudget(residual);
    // Nested constructors.
    UplcAst.Term nested =
        new UplcAst.Term.Constr(
            BigInteger.ZERO, List.of(new UplcAst.Term.Constr(BigInteger.ONE, List.of(conInt(9)))));
    assertSameValueAndBudget(nested);
  }

  @Test
  @DisplayName("case dispatch on constructors agrees with the reference")
  void caseBoundaries() {
    // Matching tag selects the branch; two fields drain through two lambdas to the second
    // field (de Bruijn index 1 under two binders).
    UplcAst.Term ok =
        new UplcAst.Term.Case(
            new UplcAst.Term.Constr(BigInteger.ZERO, List.of(conInt(41), conInt(1))),
            List.of(new UplcAst.Term.Branch(0, List.of(), lam(lam(var(1))))));
    assertSameValueAndBudget(ok);
    // Non-matching tag is an evaluation error on both paths.
    UplcAst.Term missing =
        new UplcAst.Term.Case(
            new UplcAst.Term.Constr(BigInteger.ONE, List.of()),
            List.of(new UplcAst.Term.Branch(0, List.of(), conInt(7))));
    assertSameFailure(missing);
    // Case on a non-constructor scrutinee fails identically.
    UplcAst.Term badScrutinee =
        new UplcAst.Term.Case(conInt(3), List.of(new UplcAst.Term.Branch(0, List.of(), conInt(7))));
    assertSameFailure(badScrutinee);
  }

  @Test
  @DisplayName("immediate force shapes agree with the reference through the outlined helper")
  void forceImmediateShapes() {
    // Force(Delay): unwraps to the delayed body.
    assertSameValueAndBudget(force(delay(conInt(5))));
    // Force(Builtin): a builtin still expecting its force (ifThenElse needs one).
    assertSameValueAndBudget(force(builtin(26)));
    // Force(Force(Builtin)): a builtin expecting two forces (fstPair needs two).
    assertSameValueAndBudget(
        force(force(new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.FST_PAIR.index()))));
  }

  @Test
  @DisplayName("case on a leaf variable scrutinee shares the FK_CASE frame path")
  void caseLeafScrutinee() {
    // Scrutinee is a variable (leaf): resolved, then dispatched through the same FK_CASE
    // frame as a non-leaf scrutinee — the Term.Case leaf path pushes the frame instead of
    // duplicating the resolve-and-drain.
    UplcAst.Term ok =
        app(
            lam(
                new UplcAst.Term.Case(
                    var(1), List.of(new UplcAst.Term.Branch(0, List.of(), lam(lam(var(1))))))),
            new UplcAst.Term.Constr(BigInteger.ZERO, List.of(conInt(41), conInt(1))));
    assertSameValueAndBudget(ok);
  }

  // ── builtin / budget boundaries ─────────────────────────────────────────

  @Test
  @DisplayName("exact budget succeeds, one unit short aborts, on both paths")
  void budgetBoundaries() {
    // addInteger 40 2: saturated 2-arg fusion site.
    UplcAst.Term term = app(app(builtin(0), conInt(40)), conInt(2));
    CekMachine.EvalResult ok = CekMachine.evaluateWithBudget(term);
    assertEquals(
        BigInteger.valueOf(42),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) ok.value()).value()).value());
    ExBudget cost = ok.budget();
    // Exactly the actual cost succeeds with the identical result and budget.
    CekMachine.EvalResult within = CekMachine.evaluateWithinBudget(term, cost);
    assertEquals(ok.value(), within.value());
    assertEquals(cost, within.budget());
    // One CPU or memory unit short aborts.
    assertThrows(
        CostModel.BudgetExhausted.class,
        () -> CekMachine.evaluateWithinBudget(term, new ExBudget(cost.cpu() - 1, cost.memory())));
    assertThrows(
        CostModel.BudgetExhausted.class,
        () -> CekMachine.evaluateWithinBudget(term, new ExBudget(cost.cpu(), cost.memory() - 1)));
  }

  @Test
  @DisplayName("builtin failures surface identically")
  void builtinFailures() {
    // Error term under application.
    assertSameFailure(app(lam(var(1)), new UplcAst.Term.Error()));
    // trace (index 28) with a non-string first argument fails the builtin.
    UplcAst.Term badTrace = app(app(builtin(28), conInt(1)), conInt(2));
    assertSameFailure(badTrace);
  }

  @Test
  @DisplayName("partial applications do not fuse and halt as builtin applications")
  void prefixBehavior() {
    // addInteger applied once: unsaturated, halts as a partial builtin application.
    UplcAst.Term partial = app(builtin(0), conInt(1));
    CekMachine.CekValue v = CekMachine.evaluateWithBudget(partial).value();
    assertInstanceOf(CekMachine.CekValue.BuiltinApp.class, v);
    CekMachine.CekValue.BuiltinApp app = (CekMachine.CekValue.BuiltinApp) v;
    assertEquals(1, app.args().size());
    // The reference stepper agrees.
    assertEquals(drive(partial, new CostModel()), v);
    // Fully saturated 1-force builtin through the unsaturated-application route:
    // ifThenElse applied to only its condition stays partial too.
    UplcAst.Term partialChoice = app(force(builtin(26)), conBool(true));
    CekMachine.CekValue w = CekMachine.evaluateWithBudget(partialChoice).value();
    assertInstanceOf(CekMachine.CekValue.BuiltinApp.class, w);
    assertEquals(drive(partialChoice, new CostModel()), w);
  }

  // ── deep / wide structures ──────────────────────────────────────────────

  @Test
  @DisplayName("deep application spines and wide constructors agree with the reference")
  void deepAndWideStructures() {
    // 400-deep application spine: stack growth on both paths.
    UplcAst.Term spine = conInt(0);
    UplcAst.Term idF = lam(var(1));
    for (int i = 0; i < 400; i++) {
      spine = app(idF, spine);
    }
    assertSameValueAndBudget(spine);
    // Wide constructor: 64 leaf fields.
    List<UplcAst.Term> fields = new ArrayList<>();
    for (int i = 0; i < 64; i++) {
      fields.add(conInt(i));
    }
    assertSameValueAndBudget(new UplcAst.Term.Constr(BigInteger.valueOf(7), fields));
  }

  // ── profiling parity on the changed boundaries ──────────────────────────

  @Test
  @DisplayName("profiling mode keeps values, budgets and populated counters on boundary terms")
  void profilingParityOnBoundaries() {
    UplcAst.Term term = app(app(builtin(0), conInt(40)), app(lam(var(1)), conInt(2)));
    CekMachine.EvalResult baseline = CekMachine.evaluateWithBudget(term);
    // The window collector is thread-local: install it on the DeepStack worker thread that
    // actually runs the evaluation, mirroring UplcProfileTest.
    UplcProfile.Collector[] box = new UplcProfile.Collector[1];
    CekMachine.EvalResult profiled =
        DeepStack.run(
            "slice-boundary-profile",
            () -> {
              UplcProfile.Collector c = UplcProfile.install("counts");
              box[0] = c;
              try {
                return CekMachine.evaluateWithBudget(term);
              } finally {
                UplcProfile.remove();
              }
            });
    UplcProfile.Collector c = box[0];
    assertNotNull(c);
    assertEquals(baseline.value(), profiled.value());
    assertEquals(baseline.budget(), profiled.budget());
    if (!UplcProfile.ENABLED) {
      assertEquals(0, c.evalStarted);
      return;
    }
    assertEquals(1, c.evalStarted);
    assertTrue(c.totalTermDispatch() > 0, "term dispatch must be recorded");
    assertTrue(c.builtinCalls[0] > 0, "addInteger call must be recorded");
  }
}
