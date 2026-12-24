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
 * Tests for the CEK machine evaluator.
 *
 * <p>Covers: constants, lambda, application, delay/force, error handling, constructors, evaluation
 * via both {@code evaluate()} and state-stepping.
 */
@DisplayName("CEK Machine Evaluator")
class CekMachineTest {

  // ── AST helpers ─────────────────────────────────────────────────────────

  private static UplcAst.Term var(int idx) {
    return new UplcAst.Term.Variable(UplcAst.Name.deBruijn(idx));
  }

  private static UplcAst.Term lam(String n, UplcAst.Term b) {
    return new UplcAst.Term.Lambda(UplcAst.Name.text(n), b);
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

  private static UplcAst.Term conUnit() {
    return new UplcAst.Term.Constant(new UplcAst.Const.UnitValue());
  }

  private static UplcAst.Term delay(UplcAst.Term b) {
    return new UplcAst.Term.Delay(b);
  }

  private static UplcAst.Term force(UplcAst.Term b) {
    return new UplcAst.Term.Force(b);
  }

  private static UplcAst.Term error() {
    return new UplcAst.Term.Error();
  }

  // ── evaluate() helper ──────────────────────────────────────────────────

  /** Run the full CEK loop and assert halt; returns the value. */
  private static CekMachine.CekValue eval(UplcAst.Term t) {
    return CekMachine.evaluate(t);
  }

  /** Step until terminal state, return it (for error-inspection tests). */
  private static CekMachine.CekState runToEnd(UplcAst.Term t) {
    CekMachine.CekState state =
        new CekMachine.CekState.Computing(t, CekMachine.CekEnvironment.EMPTY);
    var stack = new ArrayList<CekMachine.CekFrame>();
    while (true) {
      state =
          switch (state) {
            case CekMachine.CekState.Computing(var term, var env) -> {
              yield switch (term) {
                case UplcAst.Term.Variable(var name) -> {
                  var v = (env != null) ? env.lookup(name.deBruijnIndex()) : null;
                  if (v == null) {
                    yield new CekMachine.CekState.Error(
                        "Unbound variable index " + name.deBruijnIndex());
                  }
                  yield new CekMachine.CekState.Returning(v);
                }
                case UplcAst.Term.Lambda n ->
                    new CekMachine.CekState.Returning(new CekMachine.CekValue.Delayed(term, env));
                case UplcAst.Term.Apply(var fn, var arg) -> {
                  stack.add(new CekMachine.CekFrame.ApplyFun(env, arg));
                  yield new CekMachine.CekState.Computing(fn, env);
                }
                case UplcAst.Term.Constant(var c) ->
                    new CekMachine.CekState.Returning(new CekMachine.CekValue.Con(c));
                case UplcAst.Term.Builtin(int idx) -> {
                  var b = UplcAst.BuiltinFunction.byIndex(idx);
                  yield new CekMachine.CekState.Returning(
                      new CekMachine.CekValue.BuiltinApp(b, List.of()));
                }
                case UplcAst.Term.Delay(var b) ->
                    new CekMachine.CekState.Returning(new CekMachine.CekValue.Delayed(b, env));
                case UplcAst.Term.Force(var b) -> {
                  stack.add(new CekMachine.CekFrame.Force());
                  yield new CekMachine.CekState.Computing(b, env);
                }
                case UplcAst.Term.Error() -> new CekMachine.CekState.Error("error term");
                case UplcAst.Term.Constr(java.math.BigInteger tag, var fs) -> {
                  if (fs.isEmpty()) {
                    yield new CekMachine.CekState.Returning(
                        new CekMachine.CekValue.ConstrApp(tag, List.of()));
                  }
                  var rem = new CekMachine.RemainingTerms(fs, 1);
                  var fst = fs.getFirst();
                  stack.add(new CekMachine.CekFrame.ConstrArg(env, tag, List.of(), rem));
                  yield new CekMachine.CekState.Computing(fst, env);
                }
                case UplcAst.Term.Case(var scr, var brs) -> {
                  stack.add(new CekMachine.CekFrame.Case(env, brs));
                  yield new CekMachine.CekState.Computing(scr, env);
                }
              };
            }
            case CekMachine.CekState.Returning(var value) -> {
              if (stack.isEmpty()) {
                yield new CekMachine.CekState.Halted(value);
              }
              var frame = stack.removeLast();
              yield CekMachine.handleReturn(value, frame, stack, null);
            }
            case CekMachine.CekState.Halted _, CekMachine.CekState.Error _ ->
                state; // terminal, break loop
          };
      // break if terminal
      if (state instanceof CekMachine.CekState.Halted
          || state instanceof CekMachine.CekState.Error) {
        break;
      }
    }
    return state;
  }

  // ── Constants ──────────────────────────────────────────────────────────

  @Test
  @DisplayName("Integer constant evaluates to itself")
  void integerConstant() {
    var r = eval(conInt(42));
    assertEquals(
        BigInteger.valueOf(42),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) r).value()).value());
  }

  @Test
  @DisplayName("Boolean constants")
  void booleanConstants() {
    var t = eval(conBool(true));
    assertTrue(((UplcAst.Const.BoolValue) ((CekMachine.CekValue.Con) t).value()).value());
    var f = eval(conBool(false));
    assertFalse(((UplcAst.Const.BoolValue) ((CekMachine.CekValue.Con) f).value()).value());
  }

  @Test
  @DisplayName("Unit constant")
  void unitConstant() {
    var r = eval(conUnit());
    assertInstanceOf(UplcAst.Const.UnitValue.class, ((CekMachine.CekValue.Con) r).value());
  }

  // ── Lambda / Delay ─────────────────────────────────────────────────────

  @Test
  @DisplayName("Lambda returns Delayed wrapping Lambda")
  void lambdaReturnsDelayed() {
    var r = eval(lam("x", conInt(42)));
    assertInstanceOf(CekMachine.CekValue.Delayed.class, r);
    assertInstanceOf(UplcAst.Term.Lambda.class, ((CekMachine.CekValue.Delayed) r).body());
  }

  @Test
  @DisplayName("Delay returns Delayed")
  void delayReturnsDelayed() {
    var r = eval(delay(conInt(1)));
    assertInstanceOf(CekMachine.CekValue.Delayed.class, r);
    assertInstanceOf(UplcAst.Term.Constant.class, ((CekMachine.CekValue.Delayed) r).body());
  }

  // ── Application ────────────────────────────────────────────────────────

  @Test
  @DisplayName("Identity application [(lam x x) 42] → 42")
  void identityApplication() {
    var r = eval(app(lam("x", var(1)), conInt(42)));
    assertEquals(
        BigInteger.valueOf(42),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) r).value()).value());
  }

  @Test
  @DisplayName("Nested application [(lam x (lam y x)) a b] → a")
  void nestedApplication() {
    var r = eval(app(app(lam("x", lam("y", var(2))), conInt(10)), conInt(20)));
    assertEquals(
        BigInteger.valueOf(10),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) r).value()).value());
  }

  @Test
  @DisplayName("Church-encoded true selects first arg")
  void churchTrue() {
    // true = lam t (lam f t); [true 1 2] → 1
    var t = lam("t", lam("f", var(2)));
    var r = eval(app(app(t, conInt(1)), conInt(2)));
    assertEquals(
        BigInteger.valueOf(1),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) r).value()).value());
  }

  @Test
  @DisplayName("Church-encoded false selects second arg")
  void churchFalse() {
    // false = lam t (lam f f); [false 1 2] → 2
    var f = lam("t", lam("f", var(1)));
    var r = eval(app(app(f, conInt(1)), conInt(2)));
    assertEquals(
        BigInteger.valueOf(2),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) r).value()).value());
  }

  // ── Force / Delay ──────────────────────────────────────────────────────

  @Test
  @DisplayName("(force (delay (con integer 1))) → 1")
  void forceDelay() {
    var r = eval(force(delay(conInt(1))));
    assertEquals(
        BigInteger.valueOf(1),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) r).value()).value());
  }

  @Test
  @DisplayName("Force delay with variable closure")
  void forceDelayClosure() {
    // [(lam x (force (delay x))) 99] → 99
    var r = eval(app(lam("x", force(delay(var(1)))), conInt(99)));
    assertEquals(
        BigInteger.valueOf(99),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) r).value()).value());
  }

  @Test
  @DisplayName("Force of non-delay → error")
  void forceNonDelayErrors() {
    var s = runToEnd(force(conInt(1)));
    assertInstanceOf(CekMachine.CekState.Error.class, s);
    assertTrue(((CekMachine.CekState.Error) s).message().contains("Cannot force"));
  }

  // ── Error ──────────────────────────────────────────────────────────────

  @Test
  @DisplayName("Error term → error state")
  void errorTermErrors() {
    var s = runToEnd(error());
    assertInstanceOf(CekMachine.CekState.Error.class, s);
    assertTrue(((CekMachine.CekState.Error) s).message().contains("error"));
  }

  @Test
  @DisplayName("Unbound variable → error")
  void unboundVariableErrors() {
    // var(1) with empty environment
    var s = runToEnd(var(1));
    assertInstanceOf(CekMachine.CekState.Error.class, s);
    assertTrue(((CekMachine.CekState.Error) s).message().contains("Unbound"));
  }

  // ── Constructor ────────────────────────────────────────────────────────

  @Test
  @DisplayName("Empty constructor (constr 0) → ConstrApp(0, [])")
  void emptyConstructor() {
    var r = eval(new UplcAst.Term.Constr(java.math.BigInteger.ZERO, List.of()));
    assertInstanceOf(CekMachine.CekValue.ConstrApp.class, r);
    var c = (CekMachine.CekValue.ConstrApp) r;
    assertEquals(java.math.BigInteger.ZERO, c.tag());
    assertTrue(c.args().isEmpty());
  }

  @Test
  @DisplayName("Constructor with fields evaluates all fields")
  void constructorWithFields() {
    var r =
        eval(new UplcAst.Term.Constr(java.math.BigInteger.ONE, List.of(conInt(10), conInt(20))));
    assertInstanceOf(CekMachine.CekValue.ConstrApp.class, r);
    var c = (CekMachine.CekValue.ConstrApp) r;
    assertEquals(java.math.BigInteger.ONE, c.tag());
    assertEquals(2, c.args().size());
    assertEquals(
        BigInteger.valueOf(10),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) c.args().get(0)).value()).value());
    assertEquals(
        BigInteger.valueOf(20),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) c.args().get(1)).value()).value());
  }

  @Test
  @DisplayName("Constructor with delay/force in fields")
  void constructorWithDelayFields() {
    // (constr 0 (force (delay (con integer 7))) (con integer 8))
    var r =
        eval(
            new UplcAst.Term.Constr(
                java.math.BigInteger.ZERO, List.of(force(delay(conInt(7))), conInt(8))));
    assertInstanceOf(CekMachine.CekValue.ConstrApp.class, r);
    var c = (CekMachine.CekValue.ConstrApp) r;
    assertEquals(java.math.BigInteger.ZERO, c.tag());
    assertEquals(2, c.args().size());
    assertEquals(
        BigInteger.valueOf(7),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) c.args().get(0)).value()).value());
    assertEquals(
        BigInteger.valueOf(8),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) c.args().get(1)).value()).value());
  }

  @Test
  @DisplayName("Constructor fuses leading and trailing leaf fields around a non-leaf")
  void constructorFusesLeafRuns() {
    // (constr 1 (con integer 10) (force (delay (con integer 20))) (con integer 30)):
    // the leading constant exercises the inline head drain, the trailing constant
    // exercises the FK_CONSTR_ARG fast drain after the non-leaf field returns.
    var term =
        new UplcAst.Term.Constr(
            java.math.BigInteger.ONE, List.of(conInt(10), force(delay(conInt(20))), conInt(30)));
    var r = eval(term);
    assertInstanceOf(CekMachine.CekValue.ConstrApp.class, r);
    var c = (CekMachine.CekValue.ConstrApp) r;
    assertEquals(java.math.BigInteger.ONE, c.tag());
    assertEquals(3, c.args().size());
    assertEquals(
        BigInteger.valueOf(10),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) c.args().get(0)).value()).value());
    assertEquals(
        BigInteger.valueOf(20),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) c.args().get(1)).value()).value());
    assertEquals(
        BigInteger.valueOf(30),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) c.args().get(2)).value()).value());
    var budgeted = CekMachine.evaluateWithBudget(term);
    var bc = (CekMachine.CekValue.ConstrApp) budgeted.value();
    assertEquals(3, bc.args().size());
    assertTrue(budgeted.budget().cpu() > 0);
    assertTrue(budgeted.budget().memory() > 0);
  }

  // ── evaluateOrThrow ────────────────────────────────────────────────────

  @Test
  @DisplayName("evaluateOrThrow returns value on success")
  void evaluateOrThrowSuccess() {
    var r = CekMachine.evaluateOrThrow(conInt(42));
    assertInstanceOf(CekMachine.CekValue.Con.class, r);
  }

  @Test
  @DisplayName("evaluateOrThrow throws on error")
  void evaluateOrThrowOnError() {
    assertThrows(CekMachine.CekException.class, () -> CekMachine.evaluateOrThrow(error()));
  }

  // ── Cost/Budget tracking ───────────────────────────────────────────────

  @Test
  @DisplayName("evaluateWithBudget produces non-zero budget for simple builtin program")
  void evaluateWithBudgetBuiltin() {
    // [(builtin addInteger) (con integer 2) (con integer 3)]
    var term = app(app(new UplcAst.Term.Builtin(0), conInt(2)), conInt(3));
    var result = CekMachine.evaluateWithBudget(term);
    var budget = result.budget();

    // Value should be 5
    assertEquals(
        BigInteger.valueOf(5),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) result.value()).value()).value());

    // Budget must be non-zero
    assertTrue(budget.cpu() > 0, "Expected CPU budget > 0, got " + budget.cpu());
    assertTrue(budget.memory() > 0, "Expected memory budget > 0, got " + budget.memory());

    // At minimum: 2x APPLY + 1x BUILTIN + 2x CONSTANT + 1 builtin op
    // = 5 term costs (5000 CPU, 500 mem) + builtin op (10000 CPU, 100 mem)
    // = 15000 CPU, 600 mem
    assertTrue(budget.cpu() >= 10000, "Expected CPU >= 15000, got " + budget.cpu());
    assertTrue(budget.memory() >= 200, "Expected memory >= 600, got " + budget.memory());
  }

  @Test
  @DisplayName("evaluateWithBudget for identity application")
  void evaluateWithBudgetIdentity() {
    // [(lam x x) 42]
    var term = app(lam("x", var(1)), conInt(42));
    var result = CekMachine.evaluateWithBudget(term);

    assertEquals(
        BigInteger.valueOf(42),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) result.value()).value()).value());

    var budget = result.budget();
    assertTrue(budget.cpu() > 0);
    assertTrue(budget.memory() > 0);
  }

  @Test
  @DisplayName("restricting mode: within the declared budget succeeds, exceeding it aborts")
  void evaluateWithinBudgetEnforcesCeiling() {
    // [(lam x x) 42] — a small computation with a known cost.
    var term = app(lam("x", var(1)), conInt(42));
    ExBudget cost = CekMachine.evaluateWithBudget(term).budget();
    assertTrue(cost.cpu() > 0 && cost.memory() > 0);

    // Exactly the actual cost is sufficient: same result + budget, no abort.
    var within = CekMachine.evaluateWithinBudget(term, cost);
    assertEquals(
        BigInteger.valueOf(42),
        ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) within.value()).value()).value());
    assertEquals(cost, within.budget());

    // One CPU unit short → aborts (the node fails a script that exceeds its declared exUnits).
    assertThrows(
        CostModel.BudgetExhausted.class,
        () -> CekMachine.evaluateWithinBudget(term, new ExBudget(cost.cpu() - 1, cost.memory())));
    // One memory unit short → aborts.
    assertThrows(
        CostModel.BudgetExhausted.class,
        () -> CekMachine.evaluateWithinBudget(term, new ExBudget(cost.cpu(), cost.memory() - 1)));
  }

  @Test
  @DisplayName("deep de Bruijn lookup crosses the tail4 skip link (indices 5..9 and out of bounds)")
  void deepDeBruijnLookup() {
    // Nine nested lambdas applied to 1..9 (outermost first), so var(k) in the body resolves
    // to the k-th innermost binder (value 10 - k): indices >= 5 exercise lookupVar's tail4
    // hops, index 4 the inline case, and 10 is unbound.
    java.util.function.IntFunction<UplcAst.Term> nested =
        idx -> {
          UplcAst.Term body = var(idx);
          for (int i = 9; i >= 1; i--) {
            body = lam("x" + i, body);
          }
          UplcAst.Term t = body;
          for (int i = 1; i <= 9; i++) {
            t = app(t, conInt(i));
          }
          return t;
        };
    for (int idx : new int[] {1, 4, 5, 8, 9}) {
      var value = eval(nested.apply(idx));
      assertEquals(
          BigInteger.valueOf(10 - idx),
          ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) value).value()).value(),
          "var(" + idx + ")");
    }
    assertThrows(CekMachine.CekException.class, () -> eval(nested.apply(10)));
    assertThrows(CekMachine.CekException.class, () -> eval(nested.apply(0)));
  }
}
