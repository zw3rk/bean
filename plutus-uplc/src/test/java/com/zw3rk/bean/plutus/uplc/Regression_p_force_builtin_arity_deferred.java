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

import java.math.BigInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Regression P-FORCE: a builtin's force/apply arity error must be raised <em>at the offending force
 * or apply</em>, not deferred to the top-level result.
 *
 * <p>The defect. bean's {@code Force} frame simply incremented the {@code BuiltinApp}'s force
 * counter and {@code applyFunToArg} simply collected the argument; the only unconditional arity
 * check ran when the machine halted, on the <em>top-level</em> value. A mis-forced builtin that is
 * computed and then <em>discarded</em> — bound to an unused lambda parameter, dropped in an {@code
 * ifThenElse} branch, anywhere it does not end up as the program's result — therefore never
 * reached that check, and the script succeeded. Upstream errors immediately:
 *
 * <ul>
 *   <li>{@code forceEvaluate} on a {@code VBuiltin} whose runtime is not {@code BuiltinExpectForce}
 *       throws {@code BuiltinTermArgumentExpectedMachineError};
 *   <li>{@code applyEvaluate} on a {@code VBuiltin} whose runtime is not {@code
 *       BuiltinExpectArgument} throws {@code UnexpectedBuiltinTermArgumentMachineError}.
 * </ul>
 *
 * (IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4, {@code
 * untyped-plutus-core/src/UntypedPlutusCore/Evaluation/Machine/Cek/Internal.hs}.)
 *
 * <p>Why it matters. This is a <em>result</em> divergence, not a budget one: bean computed {@code
 * is_valid = true} where every other node computes {@code false}. A ~20-byte script posted by
 * anyone reaches it — forging on it produces a block the network rejects, and following a block
 * whose flag is {@code false} makes bean's phase-2 monitor disagree with the chain.
 *
 * <p>Every (−) case below is a program upstream <em>rejects</em>; every (+) case is one upstream
 * <em>accepts</em>, including the legitimately partial and legitimately forced builtins that must
 * keep flowing through a discard position untouched. The top-level variants live in {@code
 * conformance/uplc/evaluation/builtin/interleaving/}; these pin the discarded-position ones that
 * corpus does not cover.
 */
final class Regression_p_force_builtin_arity_deferred {

  /** Evaluate a textual UPLC program through the production path (parse → de Bruijn → CEK). */
  private static CekMachine.EvalResult eval(String source) {
    UplcAst.Program program = UplcParser.toDeBruijn(UplcParser.parse(source));
    return CekMachine.evaluateWithBudget(program.term());
  }

  private static BigInteger intOf(CekMachine.CekValue v) {
    return ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) v).value()).value();
  }

  // ── (−) programs upstream rejects ───────────────────────────────────────

  @Test
  @DisplayName("(−) forcing a zero-force builtin errors even when the value is discarded")
  void discardedOverForcedAddIntegerFails() {
    // The finding's first concrete failure. addInteger takes no type argument, so the force is
    // BuiltinTermArgumentExpectedMachineError upstream. bean used to set forces=1, bind the value
    // to the unused `x`, and return (con integer 1) — the script SUCCEEDED where the node fails it.
    assertThrows(
        CekMachine.CekException.class,
        () -> eval("(program 1.0.0 [ (lam x (con integer 1)) (force (builtin addInteger)) ])"));
  }

  @Test
  @DisplayName("(−) applying an unforced one-force builtin errors even when the value is discarded")
  void discardedUnforcedMkConsFails() {
    // The finding's second concrete failure. mkCons expects a force before any term argument, so
    // the apply is UnexpectedBuiltinTermArgumentMachineError upstream. bean used to return the
    // partial BuiltinApp, discard it, and answer (con unit ()).
    assertThrows(
        CekMachine.CekException.class,
        () ->
            eval(
                "(program 1.0.0 [ (lam x (con unit ())) [ (builtin mkCons) (con integer 1) ] ])"));
  }

  @Test
  @DisplayName("(−) over-forcing a one-force builtin errors even when the value is discarded")
  void discardedDoubleForcedIfThenElseFails() {
    // (force (force (builtin ifThenElse))) is `iteForcedForced` in the interleaving corpus, where
    // it is the top-level result and so the halt-time check caught it. Discarded, nothing did.
    assertThrows(
        CekMachine.CekException.class,
        () ->
            eval(
                "(program 1.0.0"
                    + " [ (lam x (con integer 1)) (force (force (builtin ifThenElse))) ])"));
  }

  @Test
  @DisplayName("(−) applying an under-forced two-force builtin errors even when discarded")
  void discardedUnderForcedChooseListFails() {
    // chooseList :: forall a b. [a] -> b -> b -> b needs TWO forces before its first argument.
    assertThrows(
        CekMachine.CekException.class,
        () ->
            eval(
                "(program 1.0.0 [ (lam x (con integer 1))"
                    + " [ (force (builtin chooseList)) (con (list integer) [ ]) ] ])"));
  }

  @Test
  @DisplayName("(−) forcing a partially-applied builtin errors even when discarded")
  void discardedForceOfPartiallyAppliedBuiltinFails() {
    // `multiplyIntegerForceError2` in the interleaving corpus, moved into a discard position.
    assertThrows(
        CekMachine.CekException.class,
        () ->
            eval(
                "(program 1.0.0 [ (lam x (con integer 1))"
                    + " (force [ (builtin multiplyInteger) (con integer 11) ]) ])"));
  }

  // ── (+) programs upstream accepts — these must keep working ─────────────

  @Test
  @DisplayName("(+) a correctly forced mkCons still evaluates")
  void forcedMkConsStillEvaluates() {
    var result =
        eval(
            "(program 1.0.0 [ [ (force (builtin mkCons)) (con integer 0) ]"
                + " (con (list integer) [ 1, 2 ]) ])");
    var list = (UplcAst.Const.ProtoList) ((CekMachine.CekValue.Con) result.value()).value();
    assertEquals(3, list.elements().size(), "mkCons must cons its head onto the list");
    assertEquals(
        BigInteger.ZERO, ((UplcAst.Const.IntegerValue) list.elements().get(0)).value(), "head");
  }

  @Test
  @DisplayName("(+) an unforced addInteger still evaluates")
  void unforcedAddIntegerStillEvaluates() {
    var result =
        eval("(program 1.0.0 [ [ (builtin addInteger) (con integer 1) ] (con integer 2) ])");
    assertEquals(BigInteger.valueOf(3), intOf(result.value()));
  }

  @Test
  @DisplayName("(+) a legitimately partial zero-force builtin survives a discard position")
  void discardedPartialAddIntegerStillSucceeds() {
    // forces == requiredForceCount == 0 with one of two arguments collected: a perfectly legal
    // value upstream, so tightening the checks must not reject it.
    var result =
        eval(
            "(program 1.0.0"
                + " [ (lam x (con integer 1)) [ (builtin addInteger) (con integer 7) ] ])");
    assertEquals(BigInteger.ONE, intOf(result.value()));
  }

  @Test
  @DisplayName("(+) a legitimately forced one-force builtin survives a discard position")
  void discardedForcedIfThenElseStillSucceeds() {
    // forces == requiredForceCount == 1 with no arguments: `iteForced` in the corpus, discarded.
    var result =
        eval("(program 1.0.0 [ (lam x (con integer 1)) (force (builtin ifThenElse)) ])");
    assertEquals(BigInteger.ONE, intOf(result.value()));
  }

  @Test
  @DisplayName("(+) a forced, partially-applied builtin is itself a legal result")
  void forcedPartiallyAppliedBuiltinIsStillAValue() {
    // The shape of `iteWrongCondTypePartiallyApplied` (golden budget {cpu: 96100 | mem: 700}): a
    // forced ifThenElse holding two of its three arguments is a value, not an error.
    var result =
        eval(
            "(program 1.0.0 [ [ (force (builtin ifThenElse)) (con string \"a\") ]"
                + " (con string \"b\") ])");
    var app = (CekMachine.CekValue.BuiltinApp) result.value();
    assertEquals(UplcAst.BuiltinFunction.IF_THEN_ELSE, app.builtin());
    assertEquals(1, app.forces());
    assertEquals(2, app.args().size());
  }
}
