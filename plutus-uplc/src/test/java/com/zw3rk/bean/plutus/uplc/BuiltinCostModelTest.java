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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class BuiltinCostModelTest {

  @Test
  void missingBuiltinEntryInCostModelThrowsCekException() {
    BuiltinCostModel empty = BuiltinCostModel.fromObject(Map.of());
    assertThrows(
        CekMachine.CekException.class,
        () ->
            empty.cost(
                UplcAst.BuiltinFunction.ADD_INTEGER,
                List.of(
                    new UplcAst.Const.IntegerValue(BigInteger.ONE),
                    new UplcAst.Const.IntegerValue(BigInteger.ONE))),
        "BuiltinCostModel.cost must fail closed when a builtin entry is missing");
    assertThrows(
        CekMachine.CekException.class,
        () ->
            BuiltinCostModel.DEFAULT.cost(
                UplcAst.BuiltinFunction.BLS12_381_G1_ADD_AGGREGATE, List.of()),
        "non-canonical sentinel builtin without a cost entry must fail closed in cost()");
  }

  @Test
  void everyAvailableCanonicalBuiltinHasCostEntryInMatchingTemplate() {
    for (PlutusLanguage lang : PlutusLanguage.values()) {
      for (int pv = 7; pv <= 12; pv++) {
        CostModelTemplate template = CostModelTemplate.forLanguageAndProtocol(lang, pv);
        BuiltinCostModel model = BuiltinCostModel.load(template.builtinsResource());
        for (UplcAst.BuiltinFunction fn : UplcAst.BuiltinFunction.values()) {
          if (fn.index() >= UplcAst.BuiltinFunction.FIRST_NON_CANONICAL_INDEX) {
            continue;
          }
          if (BuiltinAvailability.isAvailable(fn, lang, pv)) {
            assertTrue(
                model.argMask(fn) >= 0,
                "missing cost model entry for available builtin "
                    + fn
                    + " in "
                    + lang
                    + " at PV"
                    + pv
                    + " ("
                    + template
                    + ")");
          }
        }
      }
    }
  }
}
