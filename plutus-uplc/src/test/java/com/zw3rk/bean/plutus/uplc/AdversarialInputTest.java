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
