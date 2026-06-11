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
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Adversarial input tests — malformed, edge-case, and resource-exhaustion
 * inputs that must not crash the evaluator.
 */
class AdversarialInputTest {

  // ---- Truncated flat encoding ----

  @Test void truncatedFlat() {
    assertThrows(Exception.class, () -> UplcFlatDecoder.decode(new byte[]{0x08}));
    assertThrows(Exception.class, () -> UplcFlatDecoder.decode(new byte[0]));
  }

  // ---- Huge / negative integers ----

  @Test void hugeInteger() {
    var v = new BigInteger("9".repeat(50));
    var r = CekMachine.evaluateOrThrow(new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(v)));
    assertNotNull(r);
  }

  @Test void negativeInteger() {
    var r = CekMachine.evaluateOrThrow(new UplcAst.Term.Constant(
        new UplcAst.Const.IntegerValue(BigInteger.valueOf(-1))));
    assertNotNull(r);
  }

  // ---- Deep recursion (CEK stack must not StackOverflow) ----


  @Test void deepDelayForce() {
    UplcAst.Term t = new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.ONE));
    for (int i = 0; i < 50; i++) t = new UplcAst.Term.Delay(t);
    for (int i = 0; i < 50; i++) t = new UplcAst.Term.Force(t);
    var tFinal2 = t;
    assertDoesNotThrow(() -> CekMachine.evaluate(tFinal2));
  }

  // ---- Empty/edge ----

  @Test void emptyBytestring() {
    assertNotNull(CekMachine.evaluateOrThrow(
        new UplcAst.Term.Constant(new UplcAst.Const.ByteStringValue(new byte[0]))));
  }


  @Test void largeBytestring() {
    var r = CekMachine.evaluateOrThrow(
        new UplcAst.Term.Constant(new UplcAst.Const.ByteStringValue(new byte[1024 * 1024])));
    assertNotNull(r);
  }
}
