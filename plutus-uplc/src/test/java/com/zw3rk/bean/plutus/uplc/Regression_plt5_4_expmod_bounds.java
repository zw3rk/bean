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
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression PLT5-4: {@code expModInteger} must enforce upstream {@code
 * PlutusCore/Crypto/ExpMod.hs:17-50} bounds — {@code sizeLimit = 2^8191 - 1} on the modulus
 * (first), then {@code m == 1 -> 0}, then the zero-base/negative-exponent, base and exponent bounds
 * in order.
 *
 * <p>Bean previously checked only {@code m > 0}, accepting (and running {@code BigInteger.modPow}
 * on) multi-megabit operands the Haskell CEK machine rejects immediately (Phase-2 split + CPU DoS).
 */
class Regression_plt5_4_expmod_bounds {

  private static final BigInteger EXP_MOD_MAX =
      BigInteger.ONE.shiftLeft(8191).subtract(BigInteger.ONE);
  private static final BigInteger EXP_MOD_MIN = BigInteger.ONE.shiftLeft(8191).negate();

  private static UplcAst.Const evalExpMod(BigInteger base, BigInteger exp, BigInteger mod) {
    return Builtins.evaluateBuiltin(
        UplcAst.BuiltinFunction.EXP_MOD_INTEGER,
        List.of(
            new UplcAst.Const.IntegerValue(base),
            new UplcAst.Const.IntegerValue(exp),
            new UplcAst.Const.IntegerValue(mod)));
  }

  /** A modulus above {@code 2^8191 - 1} must fail (adversarial: bean previously succeeded). */
  @Test
  void oversizeModulusThrows() {
    assertThrows(
        CekMachine.CekException.class,
        () -> evalExpMod(BigInteger.TWO, BigInteger.ONE, EXP_MOD_MAX.add(BigInteger.ONE)));
  }

  /** A base above {@code 2^8191 - 1} must fail (adversarial). */
  @Test
  void oversizeBaseThrows() {
    assertThrows(
        CekMachine.CekException.class,
        () -> evalExpMod(EXP_MOD_MAX.add(BigInteger.ONE), BigInteger.ONE, BigInteger.valueOf(5)));
  }

  /** An exponent above {@code 2^8191 - 1} must fail (adversarial). */
  @Test
  void oversizeExponentThrows() {
    assertThrows(
        CekMachine.CekException.class,
        () -> evalExpMod(BigInteger.TWO, EXP_MOD_MAX.add(BigInteger.ONE), BigInteger.valueOf(5)));
  }

  /** A base below {@code -2^8191} must fail (adversarial). */
  @Test
  void undersizeBaseThrows() {
    assertThrows(
        CekMachine.CekException.class,
        () ->
            evalExpMod(
                EXP_MOD_MIN.subtract(BigInteger.ONE), BigInteger.ONE, BigInteger.valueOf(5)));
  }

  /** An exponent below {@code -2^8191} must fail (adversarial). */
  @Test
  void undersizeExponentThrows() {
    assertThrows(
        CekMachine.CekException.class,
        () ->
            evalExpMod(
                BigInteger.TWO, EXP_MOD_MIN.subtract(BigInteger.ONE), BigInteger.valueOf(5)));
  }

  /** {@code 0 ^ negative} must fail with a script error (adversarial). */
  @Test
  void zeroBaseNegativeExponentThrows() {
    assertThrows(
        CekMachine.CekException.class,
        () -> evalExpMod(BigInteger.ZERO, BigInteger.valueOf(-1), BigInteger.valueOf(7)));
  }

  /** A non-positive modulus still fails (control: unchanged behaviour). */
  @Test
  void nonPositiveModulusThrows() {
    assertThrows(
        CekMachine.CekException.class,
        () -> evalExpMod(BigInteger.TWO, BigInteger.TEN, BigInteger.ZERO));
    assertThrows(
        CekMachine.CekException.class,
        () -> evalExpMod(BigInteger.TWO, BigInteger.TEN, BigInteger.valueOf(-7)));
  }

  /** {@code m == 1} returns 0 without touching the base/exponent path (control). */
  @Test
  void modulusOneReturnsZero() {
    assertEquals(
        new UplcAst.Const.IntegerValue(BigInteger.ZERO),
        evalExpMod(BigInteger.TWO, BigInteger.TEN, BigInteger.ONE));
  }

  /** An ordinary computation is unaffected (control). */
  @Test
  void ordinaryExpModSucceeds() {
    assertEquals(
        new UplcAst.Const.IntegerValue(BigInteger.valueOf(24)),
        evalExpMod(BigInteger.TWO, BigInteger.TEN, BigInteger.valueOf(1000)));
  }

  /** Boundary values {@code ±2^8191 ∓ 1} are accepted (control: no off-by-one). */
  @Test
  void boundaryValuesSucceed() {
    assertEquals(
        new UplcAst.Const.IntegerValue(BigInteger.TWO),
        evalExpMod(BigInteger.TWO, BigInteger.ONE, EXP_MOD_MAX));
    assertEquals(
        new UplcAst.Const.IntegerValue(EXP_MOD_MAX.mod(BigInteger.valueOf(5))),
        evalExpMod(EXP_MOD_MAX, BigInteger.ONE, BigInteger.valueOf(5)));
    assertEquals(
        new UplcAst.Const.IntegerValue(BigInteger.ONE),
        evalExpMod(BigInteger.ONE, EXP_MOD_MAX, BigInteger.valueOf(5)));
  }
}
