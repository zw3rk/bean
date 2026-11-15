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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression HC9 review F2: the tier shadow comparator compared two independently built shared
 * {@code Data} trees with an unbounded structural walk — exponential in the depth (60 doublings did
 * not finish in 10 s). It now walks at most its pair budget and reports UNDECIDED beyond it.
 *
 * <p>(-) hangs before the fix (the timeout fails it); (+) small values are still decided.
 */
final class Regression_hc9_f2_shadow_comparator_bounded {

  private static UplcAst.Const eval(UplcAst.BuiltinFunction fn, UplcAst.Const... args) {
    return Builtins.evaluateBuiltin(fn, List.of(args));
  }

  private static CekMachine.CekValue doubled(int k, long leaf) {
    UplcAst.Const d = eval(UplcAst.BuiltinFunction.I_DATA, UplcAst.Const.IntegerValue.of(leaf));
    for (int i = 0; i < k; i++) {
      d =
          eval(
              UplcAst.BuiltinFunction.LIST_DATA,
              new UplcAst.Const.ProtoList(UplcAst.Type.DATA, List.of(d, d)));
    }
    return new CekMachine.CekValue.Con(d);
  }

  /** (-) Two independently built 60-doubling trees: bounded, never a definite difference. */
  @Test
  @Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void independentlyBuiltSharedTreesAreBounded() {
    assertNotEquals(
        CekValueComparator.Outcome.DIFFERENT,
        CekValueComparator.compare(doubled(60, 1), doubled(60, 1)));
  }

  /** (+) Small trees are decided both ways. */
  @Test
  void smallTreesAreDecided() {
    assertEquals(
        CekValueComparator.Outcome.EQUAL, CekValueComparator.compare(doubled(3, 1), doubled(3, 1)));
    assertEquals(
        CekValueComparator.Outcome.DIFFERENT,
        CekValueComparator.compare(doubled(3, 1), doubled(3, 2)));
  }
}
