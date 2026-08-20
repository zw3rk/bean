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
package com.zw3rk.bean.plutus.uplc.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * AR2-06 ({@code forceToConst} half) — a {@code (delay …)} thunk supplied where a builtin wants a
 * <b>constant</b> is an evaluation error, not something to be unwrapped or forced.
 *
 * <p>bean's {@code forceToConst} had two extra clauses beyond "it is already a constant": a {@code
 * Delayed} whose body was a bare {@code Constant} was silently unwrapped, and any other {@code
 * Delayed} was force-evaluated by re-entering the CEK driver. That fed every strict builtin
 * argument and the {@code chooseUnit}/{@code chooseList}/{@code chooseData} scrutinees, so scripts
 * that error on every other node succeeded here — bean could rule a transaction valid where the
 * network does not.
 *
 * <p>Oracle: {@code IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4}, {@code
 * plutus-core/untyped-plutus-core/src/UntypedPlutusCore/Evaluation/Machine/Cek/Internal.hs:711-713}
 *
 * <pre>
 *   instance HasConstant (CekValue uni fun ann) where
 *     asConstant (VCon val) = pure val
 *     asConstant _ = throwError notAConstant
 * </pre>
 *
 * <p>{@code asConstant} is the sole unlifting entry point for every argument that is not explicitly
 * {@code Opaque}. At the pinned rev exactly five {@code DefaultFun}s take a non-constant argument —
 * {@code ifThenElse}, {@code chooseUnit}, {@code trace}, {@code chooseList} and {@code chooseData}
 * (Builtins.hs:1605, 1613, 1623, 1656, 1725), and only in their <em>branch</em> positions — so
 * every other argument slot, and every scrutinee slot, goes through {@code asConstant} and rejects a
 * {@code VDelay}.
 *
 * <p>The over-reject direction matters more than the over-accept here: refusing a shape the network
 * accepts is a chain split. The controls below pin that {@code force}/{@code delay}, ordinary
 * builtin application and the branch positions of the choice builtins are untouched.
 */
final class Regression_ar2_06_delay_is_not_a_constant {

  private static UplcAst.Term conInt(long v) {
    return new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.valueOf(v)));
  }

  private static UplcAst.Term conUnit() {
    return new UplcAst.Term.Constant(new UplcAst.Const.UnitValue());
  }

  private static UplcAst.Term app(UplcAst.Term f, UplcAst.Term a) {
    return new UplcAst.Term.Apply(f, a);
  }

  private static UplcAst.Term delay(UplcAst.Term b) {
    return new UplcAst.Term.Delay(b);
  }

  private static UplcAst.Term force(UplcAst.Term b) {
    return new UplcAst.Term.Force(b);
  }

  private static UplcAst.Term lam(UplcAst.Term body) {
    return new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), body);
  }

  private static UplcAst.Term var1() {
    return new UplcAst.Term.Variable(UplcAst.Name.deBruijn(1));
  }

  /** {@code [(builtin addInteger) <a> <b>]}. */
  private static UplcAst.Term add(UplcAst.Term a, UplcAst.Term b) {
    return app(app(new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.ADD_INTEGER.index()), a), b);
  }

  /** {@code [(force (builtin chooseUnit)) <scrutinee> <branch>]}. */
  private static UplcAst.Term chooseUnit(UplcAst.Term scrutinee, UplcAst.Term branch) {
    UplcAst.Term forced =
        force(new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.CHOOSE_UNIT.index()));
    return app(app(forced, scrutinee), branch);
  }

  // ── the over-accept direction: a thunk is not a constant ─────────────────────────────────────

  @Test
  void aDelayedConstantIsNotAStrictBuiltinArgument() {
    // [(builtin addInteger) (delay (con integer 5)) (con integer 6)] — bean unwrapped the Delayed
    // and answered 11. Upstream's asConstant sees a VDelay and throws notAConstant.
    assertThrows(
        CekMachine.CekException.class,
        () -> CekMachine.evaluateOrThrow(add(delay(conInt(5)), conInt(6))),
        "a (delay (con …)) is a VDelay upstream, not a constant");
  }

  @Test
  void anArbitraryThunkIsNotAStrictBuiltinArgument() {
    // [(builtin addInteger) (delay (delay (con integer 5))) (con integer 6)] — bean force-evaluated
    // the thunk (re-entering the CEK driver) and answered 11. Upstream never looks inside it.
    assertThrows(
        CekMachine.CekException.class,
        () -> CekMachine.evaluateOrThrow(add(delay(delay(conInt(5))), conInt(6))),
        "an arbitrary delayed computation must not be force-evaluated into a constant");
  }

  @Test
  void aThunkWhoseBodyReducesToAThunkIsNotAStrictBuiltinArgument() {
    // [(builtin addInteger) (delay [(lam x x) (delay (con integer 5))]) (con integer 6)] — the same
    // re-entry route with a body that has to be beta-reduced first.
    UplcAst.Term body = app(lam(var1()), delay(conInt(5)));
    assertThrows(
        CekMachine.CekException.class,
        () -> CekMachine.evaluateOrThrow(add(delay(body), conInt(6))),
        "the thunk's body must not be evaluated to satisfy a constant argument slot");
  }

  @Test
  void aDelayedUnitIsNotAChooseUnitScrutinee() {
    // [(force chooseUnit) (delay (con unit ())) (con integer 1)] — the scrutinee is unlifted as ()
    // upstream (Builtins.hs:1613 `chooseUnitDenotation :: () -> a -> a`), so a VDelay fails there
    // too. bean unwrapped it and returned the branch.
    assertThrows(
        CekMachine.CekException.class,
        () -> CekMachine.evaluateOrThrow(chooseUnit(delay(conUnit()), conInt(1))),
        "the chooseUnit scrutinee is unlifted, so a thunk must fail");
  }

  // ── the over-reject controls: ordinary, upstream-accepted scripts still evaluate ─────────────

  @Test
  void anOrdinaryStrictBuiltinArgumentStillEvaluates() {
    assertEquals(BigInteger.valueOf(11), intOf(CekMachine.evaluateOrThrow(add(conInt(5), conInt(6)))));
  }

  @Test
  void aForcedThunkStillSatisfiesAStrictBuiltinArgument() {
    // [(builtin addInteger) (force (delay (con integer 5))) (con integer 6)] — the legitimate way
    // to hand a thunk's contents to a builtin. `force` peels the VDelay, so asConstant sees a VCon.
    assertEquals(
        BigInteger.valueOf(11),
        intOf(CekMachine.evaluateOrThrow(add(force(delay(conInt(5))), conInt(6)))));
  }

  @Test
  void aForcedThunkStillSatisfiesTheChooseUnitScrutinee() {
    assertEquals(
        BigInteger.valueOf(1),
        intOf(CekMachine.evaluateOrThrow(chooseUnit(force(delay(conUnit())), conInt(1)))));
  }

  @Test
  void aBareUnitStillSatisfiesTheChooseUnitScrutinee() {
    assertEquals(
        BigInteger.valueOf(1), intOf(CekMachine.evaluateOrThrow(chooseUnit(conUnit(), conInt(1)))));
  }

  @Test
  void theChooseUnitBranchMayStillBeAThunk() {
    // The branch position is `Opaque` upstream — chooseUnit returns it untouched, and the caller
    // forces it. This is the compiler's standard lazy-branch idiom and must keep working.
    var result = CekMachine.evaluateOrThrow(force(chooseUnit(conUnit(), delay(conInt(4)))));
    assertEquals(BigInteger.valueOf(4), intOf(result));
  }

  @Test
  void theIfThenElseBranchesMayStillBeThunks() {
    // force [[[(force ifThenElse) (con bool True)] (delay 1)] (delay 2)] — exactly what the Plutus
    // compiler emits for an if-expression. Both branches are VDelays in the Opaque slots.
    UplcAst.Term ite =
        force(new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.IF_THEN_ELSE.index()));
    UplcAst.Term t =
        force(
            app(
                app(
                    app(ite, new UplcAst.Term.Constant(new UplcAst.Const.BoolValue(true))),
                    delay(conInt(1))),
                delay(conInt(2))));
    assertEquals(BigInteger.valueOf(1), intOf(CekMachine.evaluateOrThrow(t)));
  }

  @Test
  void aDelayedValueIsStillAValueWhenNobodyUnliftsIt() {
    // (delay (con integer 5)) on its own is a perfectly good result — the strictness is only about
    // argument slots that upstream unlifts.
    assertInstanceOf(
        CekMachine.CekValue.Delayed.class, CekMachine.evaluateOrThrow(delay(conInt(5))));
  }

  private static BigInteger intOf(CekMachine.CekValue v) {
    return ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) v).value()).value();
  }
}
