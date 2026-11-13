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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.CekMachine.CekEnvironment;
import com.zw3rk.bean.plutus.uplc.CekMachine.CekValue;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The tier shadow report compares results by value, in bounded time, and logs only real drift. */
class Phase2TierShadowCompareTest {

  private static final UplcAst.Term BODY =
      new UplcAst.Term.Lambda(
          UplcAst.Name.deBruijn(1), new UplcAst.Term.Variable(UplcAst.Name.deBruijn(1)));

  private static CekMachine.EvalResult deepClosure(int n) {
    CekEnvironment env = null;
    for (int i = 0; i < n; i++) {
      env = new CekEnvironment(new CekValue.Delayed(BODY, env), env);
    }
    return new CekMachine.EvalResult(new CekValue.Delayed(BODY, env), new ExBudget(10, 20));
  }

  private static CekMachine.EvalResult bytes(byte... b) {
    return new CekMachine.EvalResult(
        new CekValue.Con(new UplcAst.Const.ByteStringValue(b)), new ExBudget(1, 1));
  }

  @Test
  @Timeout(value = 10, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void deepSharedEnvironmentClosuresReportNoDivergenceQuickly() {
    ExBudget s = new ExBudget(1, 1);
    assertFalse(
        Phase2Validator.compareTierToBaseline(deepClosure(40), null, s, deepClosure(40), null, s));
  }

  @Test
  void equalBytestringResultsAreNotReportedAsDivergence() {
    ExBudget s = new ExBudget(1, 1);
    assertFalse(
        Phase2Validator.compareTierToBaseline(
            bytes((byte) 1, (byte) 2), null, s, bytes((byte) 1, (byte) 2), null, s));
  }

  @Test
  void realValueDifferenceStillReported() {
    ExBudget s = new ExBudget(1, 1);
    assertTrue(
        Phase2Validator.compareTierToBaseline(bytes((byte) 1), null, s, bytes((byte) 2), null, s));
  }
}
