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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * AR2-06 (application half) — applying a {@code (delay …)} thunk to an argument is an
 * <b>evaluation error</b>, not a beta-reduction.
 *
 * <p>bean represents a lambda closure and a delay thunk with the same {@code CekValue.Delayed}
 * record, distinguished only by its {@code fromDelay} flag. {@code applyFunToArg} ignored the flag
 * and matched on the body: a {@code Delayed} whose body happened to be a {@code Lambda} —
 * i.e. {@code (delay (lam x x))} — was beta-reduced, and any other delayed body was evaluated and
 * then applied. Upstream does neither.
 *
 * <p>Oracle: {@code IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4},
 * {@code plutus-core/untyped-plutus-core/src/UntypedPlutusCore/Evaluation/Machine/Cek/Internal.hs:986-1008}
 * — {@code applyEvaluate} has clauses for {@code VLamAbs} and {@code VBuiltin} only:
 *
 * <pre>
 *   applyEvaluate !ctx (VLamAbs _ body env) arg = computeCek ctx (Env.cons arg env) body
 *   applyEvaluate !ctx (VBuiltin fun funTerm runtime) arg = …
 *   applyEvaluate !_ val _ =
 *     throwErrorDischarged (StructuralError NonFunctionalApplicationMachineError) val
 * </pre>
 *
 * A {@code VDelay} falls to that catch-all. This is the {@code delay}-wrapping route around the -06
 * {@code chooseData} fix, so it is an invalid-script-accepted divergence at every protocol version.
 */
final class Regression_ar2_06_delay_is_not_a_function {

  private static UplcAst.Term conInt(long v) {
    return new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.valueOf(v)));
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

  /** {@code (lam _ <body>)} with a de Bruijn binder, as the flat decoder produces. */
  private static UplcAst.Term lam(UplcAst.Term body) {
    return new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), body);
  }

  private static UplcAst.Term var1() {
    return new UplcAst.Term.Variable(UplcAst.Name.deBruijn(1));
  }

  // ── the over-accept direction ────────────────────────────────────────────────────────────────

  @Test
  void applyingADelayedLambdaIsAnError() {
    // [(delay (lam x x)) (con integer 1)] — upstream: NonFunctionalApplicationMachineError.
    assertThrows(
        CekMachine.CekException.class,
        () -> CekMachine.evaluateOrThrow(app(delay(lam(var1())), conInt(1))),
        "applying a delayed lambda must fail: a VDelay is not a function upstream");
  }

  @Test
  void applyingADelayedNonLambdaIsAnError() {
    // [(delay (con integer 1)) (con integer 2)] — bean used to evaluate the body then apply.
    assertThrows(
        CekMachine.CekException.class,
        () -> CekMachine.evaluateOrThrow(app(delay(conInt(1)), conInt(2))),
        "applying a delayed constant must fail");
  }

  @Test
  void applyingADelayedApplicationThatWouldYieldALambdaIsAnError() {
    // [(delay [(lam x x) (lam y y)]) (con integer 1)]: the delayed body reduces to a lambda, so the
    // old "evaluate the body, then apply" path succeeded. Upstream never looks inside the VDelay.
    UplcAst.Term identityOfIdentity = app(lam(var1()), lam(var1()));
    assertThrows(
        CekMachine.CekException.class,
        () -> CekMachine.evaluateOrThrow(app(delay(identityOfIdentity), conInt(1))),
        "a delayed computation that reduces to a lambda is still not a function");
  }

  // ── the over-reject direction: ordinary application and force must be untouched ──────────────

  @Test
  void anOrdinaryLambdaApplicationStillBetaReduces() {
    var result = CekMachine.evaluateOrThrow(app(lam(var1()), conInt(7)));
    assertEquals(BigInteger.valueOf(7), intOf(result));
  }

  @Test
  void forcingADelayedLambdaFirstStillYieldsAFunction() {
    // (force (delay (lam x x))) applied to 7 — the legitimate way to reach the lambda.
    var result = CekMachine.evaluateOrThrow(app(force(delay(lam(var1()))), conInt(7)));
    assertEquals(BigInteger.valueOf(7), intOf(result));
  }

  @Test
  void aDelayedValueThatIsNeverAppliedStillEvaluates() {
    // (force (delay (con integer 5))) — force, not apply, is what a thunk supports.
    var result = CekMachine.evaluateOrThrow(force(delay(conInt(5))));
    assertEquals(BigInteger.valueOf(5), intOf(result));
  }

  private static BigInteger intOf(CekMachine.CekValue v) {
    return ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) v).value()).value();
  }
}
