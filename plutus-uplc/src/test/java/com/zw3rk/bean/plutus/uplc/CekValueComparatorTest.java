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

import com.zw3rk.bean.plutus.uplc.CekMachine.CekEnvironment;
import com.zw3rk.bean.plutus.uplc.CekMachine.CekValue;
import java.math.BigInteger;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Value comparison of CEK results for the tier shadow report. */
class CekValueComparatorTest {

  private static final UplcAst.Term BODY =
      new UplcAst.Term.Lambda(
          UplcAst.Name.deBruijn(1), new UplcAst.Term.Variable(UplcAst.Name.deBruijn(1)));
  private static final UplcAst.Term OTHER_BODY =
      new UplcAst.Term.Lambda(
          UplcAst.Name.deBruijn(1), new UplcAst.Term.Variable(UplcAst.Name.deBruijn(2)));

  /**
   * An environment of {@code n} cells whose heads are closures over the tail built so far: each
   * cell is reachable through its tail and through its successor's head, so a memo-less structural
   * compare visits 2^n paths.
   */
  private static CekEnvironment deep(int n, UplcAst.Term body) {
    CekEnvironment env = null;
    for (int i = 0; i < n; i++) {
      env = new CekEnvironment(new CekValue.Delayed(body, env), env);
    }
    return env;
  }

  private static CekValue closure(int n, UplcAst.Term body) {
    return new CekValue.Delayed(body, deep(n, body));
  }

  @Test
  @Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void deepSharedTailClosuresCompareEqualQuickly() {
    long t0 = System.nanoTime();
    assertEquals(
        CekValueComparator.Outcome.EQUAL,
        CekValueComparator.compare(closure(40, BODY), closure(40, BODY)));
    assertEquals(true, (System.nanoTime() - t0) < 1_000_000_000L, "must finish in under a second");
  }

  @Test
  @Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void deepClosureWithDifferentBodyIsDifferent() {
    // The difference sits at the bottom of the chain; the compare must still find it.
    CekValue a = closure(40, BODY);
    CekValue b = new CekValue.Delayed(BODY, deepWithBottomBody(40));
    assertEquals(CekValueComparator.Outcome.DIFFERENT, CekValueComparator.compare(a, b));
  }

  private static CekEnvironment deepWithBottomBody(int n) {
    CekEnvironment env = null;
    for (int i = 0; i < n; i++) {
      env = new CekEnvironment(new CekValue.Delayed(i == 0 ? OTHER_BODY : BODY, env), env);
    }
    return env;
  }

  @Test
  void equalBytestringDataAndBlsResultsAreEqualDespiteDistinctArrays() {
    byte[] bytes = {1, 2, 3};
    for (int kind = 0; kind < 5; kind++) {
      assertEquals(
          CekValueComparator.Outcome.EQUAL,
          CekValueComparator.compare(con(kind, bytes.clone()), con(kind, bytes.clone())),
          "kind " + kind);
      assertEquals(
          CekValueComparator.Outcome.DIFFERENT,
          CekValueComparator.compare(con(kind, bytes.clone()), con(kind, new byte[] {1, 2, 4})),
          "kind " + kind + " negative");
    }
  }

  private static CekValue con(int kind, byte[] b) {
    return new CekValue.Con(
        switch (kind) {
          case 0 -> new UplcAst.Const.ByteStringValue(b);
          case 1 -> new UplcAst.Const.DataValue(b);
          case 2 -> new UplcAst.Const.Bls12_381_G1_Element(b);
          case 3 -> new UplcAst.Const.Bls12_381_G2_Element(b);
          default -> new UplcAst.Const.Bls12_381_MlResult(b);
        });
  }

  @Test
  void arraysInsideListsAndConstructorsCompareByValue() {
    CekValue a =
        new CekValue.ConstrApp(
            BigInteger.ONE,
            List.of(
                new CekValue.Con(
                    new UplcAst.Const.ProtoPair(
                        new UplcAst.Const.ByteStringValue(new byte[] {9}),
                        new UplcAst.Const.IntegerValue(BigInteger.TEN)))));
    CekValue b =
        new CekValue.ConstrApp(
            BigInteger.ONE,
            List.of(
                new CekValue.Con(
                    new UplcAst.Const.ProtoPair(
                        new UplcAst.Const.ByteStringValue(new byte[] {9}),
                        new UplcAst.Const.IntegerValue(BigInteger.TEN)))));
    assertEquals(CekValueComparator.Outcome.EQUAL, CekValueComparator.compare(a, b));
  }

  @Test
  void differentIntegerAndDifferentClassAreDifferent() {
    CekValue one = new CekValue.Con(new UplcAst.Const.IntegerValue(BigInteger.ONE));
    CekValue two = new CekValue.Con(new UplcAst.Const.IntegerValue(BigInteger.TWO));
    assertEquals(CekValueComparator.Outcome.DIFFERENT, CekValueComparator.compare(one, two));
    assertEquals(
        CekValueComparator.Outcome.DIFFERENT, CekValueComparator.compare(one, closure(1, BODY)));
  }

  @Test
  void exceededBoundIsUndecidedNeverEqualOrDifferent() {
    assertEquals(
        CekValueComparator.Outcome.UNDECIDED,
        CekValueComparator.compare(closure(40, BODY), closure(40, BODY), 3, 1_000_000));
    assertEquals(
        CekValueComparator.Outcome.UNDECIDED,
        CekValueComparator.compare(closure(40, BODY), closure(40, BODY), 512, 5));
  }
}
