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
 * BEAN-AR-20260818-06 (half 1) — {@code chooseData} with a non-{@code Data} first argument must
 * fail evaluation, not silently take the {@code Constr} branch.
 *
 * <p>Upstream {@code IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4}
 * ({@code plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:1724-1734}) types the builtin
 * as {@code chooseDataDenotation :: Data -> a -> a -> a -> a -> a -> a} — the first argument is
 * unlifted <em>as</em> {@code Data}. A constant that is not of the {@code data} universe (e.g. an
 * {@code integer}) fails unlifting, which surfaces as a {@code BuiltinResult} error → the whole
 * evaluation fails. There is no fallback branch in the reference semantics.
 *
 * <p>Before the fix, {@code CekMachine}'s {@code CHOOSE_DATA} special path silently returned
 * {@code args.get(1)} (the {@code Constr} branch) whenever {@code forceToConst} produced any
 * non-{@code DataValue} constant — every sibling choice builtin ({@code chooseUnit},
 * {@code chooseList}) already throws {@link CekMachine.CekException} on a wrong-typed scrutinee;
 * only {@code chooseData} had this silent fallback. A crafted untyped script {@code [(force
 * chooseData) (con integer 5) x y z w v]} evaluated successfully in bean and errors on
 * cardano-node — an invalid-script-accepted divergence.
 */
class Regression_choosedata_nondata_scrutinee {

  private static UplcAst.Term apply(UplcAst.Term fn, UplcAst.Const arg) {
    return new UplcAst.Term.Apply(fn, new UplcAst.Term.Constant(arg));
  }

  private static UplcAst.Const intConst(int n) {
    return new UplcAst.Const.IntegerValue(BigInteger.valueOf(n));
  }

  /** {@code (force chooseData) scrutinee 1 2 3 4 5} — the branch sentinels from the bignum regression. */
  private static UplcAst.Term chooseDataTerm(UplcAst.Const scrutinee) {
    UplcAst.Term term = new UplcAst.Term.Force(new UplcAst.Term.Builtin(36)); // CHOOSE_DATA
    term = apply(term, scrutinee);
    term = apply(term, intConst(1)); // fConstr
    term = apply(term, intConst(2)); // fMap
    term = apply(term, intConst(3)); // fList
    term = apply(term, intConst(4)); // fInteger
    term = apply(term, intConst(5)); // fByteString
    return term;
  }

  // ── The bug: a non-Data scrutinee must fail evaluation, never silently pick Constr ─────────

  @Test
  void integerScrutineeFailsEvaluation() {
    // [(force chooseData) (con integer 5) x y z w v] — the exact vector from the finding.
    UplcAst.Term term = chooseDataTerm(intConst(5));
    assertThrows(
        CekMachine.CekException.class,
        () -> CekMachine.evaluate(term),
        "chooseData with an integer scrutinee must fail evaluation (cardano-node rejects this"
            + " script), not silently select the Constr branch");
  }

  @Test
  void byteStringScrutineeFailsEvaluation() {
    UplcAst.Term term = chooseDataTerm(new UplcAst.Const.ByteStringValue(new byte[] {1, 2, 3}));
    assertThrows(
        CekMachine.CekException.class,
        () -> CekMachine.evaluate(term),
        "chooseData with a byte-string scrutinee must fail evaluation");
  }

  @Test
  void boolScrutineeFailsEvaluation() {
    UplcAst.Term term = chooseDataTerm(new UplcAst.Const.BoolValue(true));
    assertThrows(
        CekMachine.CekException.class,
        () -> CekMachine.evaluate(term),
        "chooseData with a bool scrutinee must fail evaluation");
  }

  // ── The correct case: a genuine Data scrutinee is unaffected ────────────────────────────────

  @Test
  void dataScrutineeStillSelectsCorrectBranch() {
    // I 42 (native-width int, major type 0) is a well-formed Data value — must still route to the
    // Integer branch (index 4), exactly as before the fix.
    UplcAst.Term term = chooseDataTerm(new UplcAst.Const.DataValue(new byte[] {0x18, 0x2a}));
    CekMachine.CekValue result = CekMachine.evaluate(term);
    if (result instanceof CekMachine.CekValue.Con(UplcAst.Const.IntegerValue(BigInteger n))) {
      assertEquals(4, n.intValueExact(), "well-formed Data I 42 must still select the Integer branch");
    } else {
      throw new AssertionError("chooseData did not return an integer branch: " + result);
    }
  }
}
