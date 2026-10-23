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
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.zw3rk.bean.plutus.uplc.CekMachine;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * PLT-5 — the CEK machine copied both the collected-values list and the remaining-fields list on
 * every {@code Constr} field transition, turning an {@code n}-field {@code Constr} evaluation into
 * {@code Theta(n^2)} array copies and shifts while charging only linear step costs.
 *
 * <p>Oracle: none upstream (this is bean's machine shape, not consensus semantics) — the verdict
 * is structural: evaluating one {@code n}-field {@code Constr} must perform O(n) list work, i.e.
 * complete a 150,000-field constructor in well under the timeout below, and the fields must arrive
 * in order. The pre-fix machine copies ~n/2 elements per step (~10^10 for this input) and does not
 * finish in time.
 */
final class Regression_sec_plt5_constr_arg_is_linear {

  private static UplcAst.Term constantInt(int i) {
    return new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(BigInteger.valueOf(i)));
  }

  @Test
  void constrFieldsEvaluateInOrder() {
    List<UplcAst.Term> fields = new ArrayList<>();
    fields.add(constantInt(7));
    fields.add(constantInt(42));
    fields.add(constantInt(1000));
    CekMachine.CekValue value =
        CekMachine.evaluate(new UplcAst.Term.Constr(BigInteger.valueOf(3), fields));
    assertInstanceOf(CekMachine.CekValue.ConstrApp.class, value);
    CekMachine.CekValue.ConstrApp app = (CekMachine.CekValue.ConstrApp) value;
    assertEquals(BigInteger.valueOf(3), app.tag());
    assertEquals(3, app.args().size());
    assertEquals(BigInteger.valueOf(7), ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) app.args().get(0)).value()).value());
    assertEquals(BigInteger.valueOf(42), ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) app.args().get(1)).value()).value());
    assertEquals(BigInteger.valueOf(1000), ((UplcAst.Const.IntegerValue) ((CekMachine.CekValue.Con) app.args().get(2)).value()).value());
  }

  @Test
  void wideConstrEvaluatesInLinearTime() {
    int n = 150_000;
    List<UplcAst.Term> fields = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      fields.add(constantInt(i));
    }
    UplcAst.Term term = new UplcAst.Term.Constr(BigInteger.ZERO, fields);
    CekMachine.CekValue value =
        assertTimeoutPreemptively(
            Duration.ofSeconds(60),
            () -> CekMachine.evaluate(term),
            "a 150,000-field Constr must evaluate in linear time, not Theta(n^2) copies");
    assertInstanceOf(CekMachine.CekValue.ConstrApp.class, value);
    assertEquals(n, ((CekMachine.CekValue.ConstrApp) value).args().size());
  }
}
