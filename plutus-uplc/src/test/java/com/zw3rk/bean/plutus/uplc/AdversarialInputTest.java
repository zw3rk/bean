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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Adversarial input tests — malformed, edge-case, and resource-exhaustion inputs that must not
 * crash the evaluator.
 */
class AdversarialInputTest {

  // ---- Truncated flat encoding ----

  @Test
  void truncatedFlat() {
    assertThrows(Exception.class, () -> UplcFlatDecoder.decode(new byte[] {0x08}));
    assertThrows(Exception.class, () -> UplcFlatDecoder.decode(new byte[0]));
  }

  // ---- Huge / negative integers ----

  @Test
  void hugeInteger() {
    var v = new BigInteger("9".repeat(50));
    var r =
        CekMachine.evaluateOrThrow(new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(v)));
    assertNotNull(r);
  }

  @Test
  void negativeInteger() {
    var r =
        CekMachine.evaluateOrThrow(
            new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.valueOf(-1))));
    assertNotNull(r);
  }

  // ---- Deep recursion (CEK stack must not StackOverflow) ----

  @Test
  void deepDelayForce() {
    UplcAst.Term t = new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.ONE));
    for (int i = 0; i < 50; i++) t = new UplcAst.Term.Delay(t);
    for (int i = 0; i < 50; i++) t = new UplcAst.Term.Force(t);
    var tFinal2 = t;
    assertDoesNotThrow(() -> CekMachine.evaluate(tFinal2));
  }

  // ---- U-2: deeply-nested Data must not StackOverflow during serialiseData (runs on the worker)
  // ----

  /** An {@code n}-deep single-field Constr-0 Data: {@code (D8 79 81)^n} then integer 0. */
  private static byte[] deepConstrData(int n) {
    byte[] b = new byte[3 * n + 1];
    for (int i = 0; i < n; i++) {
      b[3 * i] = (byte) 0xD8;
      b[3 * i + 1] = (byte) 0x79; // tag 121 = Constr 0
      b[3 * i + 2] = (byte) 0x81; // array of 1 field
    }
    b[3 * n] = 0x00; // innermost field: integer 0
    return b;
  }

  private static UplcAst.Term serialiseDeep(int depth) {
    return new UplcAst.Term.Apply(
        new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.SERIALISE_DATA.index()),
        new UplcAst.Term.Constant(new UplcAst.Const.DataValue(deepConstrData(depth))));
  }

  @Test
  @Timeout(60)
  void serialiseOfDeepDataDoesNotStackOverflow() {
    // 12k-deep Data — past a default platform thread's ~7k StackOverflow threshold; the phase-2
    // worker stack handles it (matching cardano-node, which serialises deep redeemers fine). This
    // is the core U-2 fix; the MAX_DATA_DEPTH cap is a backstop above any input reachable within
    // the
    // tx-size / budget limits (so not exercised here — reaching it is O(depth^2), see the
    // canonicalizeData skew follow-up for P-U3).
    ExBudget huge = new ExBudget(Long.MAX_VALUE, Long.MAX_VALUE);
    assertDoesNotThrow(() -> CekMachine.evaluateWithinBudget(serialiseDeep(12_000), huge));
  }

  // ---- U-6: forceToConst re-entry must be depth-bounded, not a StackOverflow ----

  /**
   * An {@code n}-deep chain of {@code (force chooseUnit) (delay <inner>) (delay ())}. Evaluating a
   * layer forces arg0 (the delayed inner) to a unit via {@code forceToConst}, which re-enters the
   * CEK driver ({@code run}) — so each layer adds exactly one native {@code forceToConst→run}
   * re-entry. The innermost arg0 is a bare unit constant (unwrapped directly, no further re-entry).
   * Each layer's {@code chooseUnit} is charged, so a crafted deep chain costs little budget while
   * recursing arbitrarily deep — the U-6 surface. (lode/research/fuzzing/uplc-attack-surface.md.)
   */
  private static UplcAst.Term chooseUnitReentryChain(int depth) {
    UplcAst.Term forcedChooseUnit =
        new UplcAst.Term.Force(
            new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.CHOOSE_UNIT.index()));
    UplcAst.Term unit = new UplcAst.Term.Constant(new UplcAst.Const.UnitValue());
    UplcAst.Term t = unit; // bottom: forceToConst unwraps (delay ()) directly, no re-entry
    for (int i = 0; i < depth; i++) {
      t =
          new UplcAst.Term.Apply(
              new UplcAst.Term.Apply(forcedChooseUnit, new UplcAst.Term.Delay(t)),
              new UplcAst.Term.Delay(unit));
    }
    return t;
  }

  @Test
  @Timeout(60)
  void deeplyNestedForceToConstFailsClosedNotStackOverflow() {
    // Past the re-entry cap: must fail closed with a CekException, never a StackOverflowError
    // (uncatchable in the wrong frame + host -Xss-dependent ⇒ a consensus-divergence hazard). The
    // depth-safe worker raises the ceiling; the explicit cap — not the host stack — is the bound.
    ExBudget huge = new ExBudget(Long.MAX_VALUE, Long.MAX_VALUE);
    assertThrows(
        CekMachine.CekException.class,
        () -> CekMachine.evaluateWithinBudget(chooseUnitReentryChain(11_000), huge));
  }

  @Test
  @Timeout(60)
  void deeplyNestedCborSkipFailsClosedNotStackOverflow() {
    // F6: 100_001 nested array(1) headers exceed MAX_DATA_DEPTH (100_000); Builtins.skipCborValue
    // must fail closed with a CekException, never a StackOverflowError. Run on the DeepStack thread
    // (where phase-2 eval runs), so the explicit depth cap — not the host stack — is the bound.
    byte[] data = new byte[100_002];
    java.util.Arrays.fill(data, 0, 100_001, (byte) 0x81); // array(1) ×100_001
    data[100_001] = 0x00; // innermost value: uint 0
    assertThrows(
        CekMachine.CekException.class,
        () ->
            DeepStack.run(
                "skipcbor-depth-test",
                () -> {
                  Builtins.skipCborValue(data, new int[] {0});
                  return null;
                }));
  }

  @Test
  @Timeout(60)
  void moderatelyDeepForceToConstChainEvaluates() {
    // Below the cap: a legitimately deep chain evaluates on the worker stack (real scripts nest
    // forceToConst only single digits deep, so this is already wildly generous).
    ExBudget huge = new ExBudget(Long.MAX_VALUE, Long.MAX_VALUE);
    assertDoesNotThrow(() -> CekMachine.evaluateWithinBudget(chooseUnitReentryChain(5_000), huge));
  }

  // ---- Free / out-of-range de Bruijn must error cleanly at eval (closed-term guard) ----

  @Test
  void freeOrOutOfRangeDeBruijnVarErrorsCleanly() {
    // bean rejects free/out-of-range variables at *eval* (CekEnvironment.lookup → null → a clean
    // CekState.Error), not at decode. de Bruijn index 0 is the free-variable sentinel; 1 is unbound
    // in an empty env; a huge index is out of range. All three must throw a CekException — never an
    // NPE or StackOverflow. (lode/research/fuzzing/uplc-attack-surface.md §Lower/to-confirm.)
    for (int idx : new int[] {0, 1, 1_000_000}) {
      UplcAst.Term v = new UplcAst.Term.Variable(UplcAst.Name.deBruijn(idx));
      assertThrows(CekMachine.CekException.class, () -> CekMachine.evaluate(v));
    }
  }

  // ---- Empty/edge ----

  @Test
  void emptyBytestring() {
    assertNotNull(
        CekMachine.evaluateOrThrow(
            new UplcAst.Term.Constant(new UplcAst.Const.ByteStringValue(new byte[0]))));
  }

  @Test
  void largeBytestring() {
    var r =
        CekMachine.evaluateOrThrow(
            new UplcAst.Term.Constant(new UplcAst.Const.ByteStringValue(new byte[1024 * 1024])));
    assertNotNull(r);
  }
}
