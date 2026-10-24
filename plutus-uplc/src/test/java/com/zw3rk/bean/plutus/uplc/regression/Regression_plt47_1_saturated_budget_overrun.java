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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.plutus.uplc.CostModel;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.ExBudget;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * PLT47-1: with a {@code Long.MAX_VALUE} ceiling, a positive charge that overflows {@code long}
 * throws {@link CostModel.BudgetExhausted} instead of saturating the budget at {@code
 * Long.MAX_VALUE} forever. Upstream's restricting mode ({@code
 * UntypedPlutusCore/Evaluation/Machine/Cek/ExBudgetMode.hs:125-172}) subtracts each charge from the
 * remaining budget and fails as soon as either dimension goes negative.
 *
 * <p>The model under test is a V3 model whose startup cost is {@code Long.MAX_VALUE} in both
 * dimensions (as a {@code maxBound}-padded cost-model entry rebuilds) and whose variable step costs
 * 1: the startup lands exactly on the ceiling, and the next step overflows it.
 *
 * <p>(-) cases fail before the fix (no throw) and pass after; (+) cases hold on both.
 */
final class Regression_plt47_1_saturated_budget_overrun {

  private static final ExBudget MAX = new ExBudget(Long.MAX_VALUE, Long.MAX_VALUE);

  private static CostModelFromFlat.CostModelParts maxStartupParts() {
    long[] vec =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    List<String> names = CostModelParamOrder.names(PlutusLanguage.PLUTUS_V3);
    vec[names.indexOf("cekStartupCost-exBudgetCPU")] = Long.MAX_VALUE;
    vec[names.indexOf("cekStartupCost-exBudgetMemory")] = Long.MAX_VALUE;
    vec[names.indexOf("cekVarCost-exBudgetCPU")] = 1;
    vec[names.indexOf("cekVarCost-exBudgetMemory")] = 1;
    return CostModel.fromFlatList(
        PlutusLanguage.PLUTUS_V3, vec, CostModelFromFlat.CostModelTemplate.VARIANT_E);
  }

  private static final UplcAst.Term VAR = new UplcAst.Term.Variable(UplcAst.Name.WILDCARD);

  /** (-) Reaching exactly Long.MAX_VALUE succeeds; the next positive charge throws. */
  @Test
  void overflowPastMaxCeilingThrows() {
    CostModel model =
        new CostModel(maxStartupParts(), MAX, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    assertDoesNotThrow(model::chargeStartup);
    assertEquals(Long.MAX_VALUE, model.total().cpu());
    assertEquals(Long.MAX_VALUE, model.total().memory());
    assertThrows(CostModel.BudgetExhausted.class, () -> model.addTermCost(VAR));
  }

  /** (-) The memory dimension alone overflowing throws too. */
  @Test
  void memoryOnlyOverflowThrows() {
    long[] vec =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    List<String> names = CostModelParamOrder.names(PlutusLanguage.PLUTUS_V3);
    vec[names.indexOf("cekStartupCost-exBudgetCPU")] = 10;
    vec[names.indexOf("cekStartupCost-exBudgetMemory")] = Long.MAX_VALUE;
    vec[names.indexOf("cekVarCost-exBudgetCPU")] = 1;
    vec[names.indexOf("cekVarCost-exBudgetMemory")] = 1;
    CostModel model =
        new CostModel(
            CostModel.fromFlatList(
                PlutusLanguage.PLUTUS_V3, vec, CostModelFromFlat.CostModelTemplate.VARIANT_E),
            MAX,
            CostModelFromFlat.CostModelTemplate.VARIANT_E);
    assertDoesNotThrow(model::chargeStartup);
    assertThrows(CostModel.BudgetExhausted.class, () -> model.addTermCost(VAR));
  }

  /** (+) Counting (unbudgeted) mode still saturates without throwing. */
  @Test
  void countingModeSaturatesWithoutThrowing() {
    CostModel model =
        new CostModel(maxStartupParts(), null, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    assertDoesNotThrow(model::chargeStartup);
    assertDoesNotThrow(() -> model.addTermCost(VAR));
    assertEquals(Long.MAX_VALUE, model.total().cpu());
    assertEquals(Long.MAX_VALUE, model.total().memory());
  }
}
