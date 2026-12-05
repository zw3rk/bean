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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.HardForkPParams;
import java.lang.foreign.MemorySegment;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The Alonzo-genesis cost-model seed fails closed: only PlutusV1 is a known language, every value
 * must be an exact integer, and a missing (or null) model seeds the empty map rather than a null
 * or a half-parsed vector. A lenient read would install cost parameters upstream never enacted.
 */
final class AlonzoGenesisCostModelsSeedTest {

  @Test
  void aNonV1LanguageIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerAccountingGenesisSeed.alonzoGenesisParams(alonzoJson("{\"PlutusV2\": []}")));
  }

  @Test
  void aNonIntegerValueIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerAccountingGenesisSeed.alonzoGenesisParams(alonzoJson("{\"PlutusV1\": [1.5]}")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerAccountingGenesisSeed.alonzoGenesisParams(alonzoJson("{\"PlutusV1\": [\"x\"]}")));
  }

  @Test
  void aMissingOrNullModelSeedsTheEmptyMap() {
    byte[] empty = new CostModels(Map.of()).encodeCbor();
    HardForkPParams.AlonzoGenesisParams missing =
        LedgerAccountingGenesisSeed.alonzoGenesisParams(alonzoJson(null));
    assertArrayEquals(empty, missing.costModelsCbor());
    HardForkPParams.AlonzoGenesisParams nullV1 =
        LedgerAccountingGenesisSeed.alonzoGenesisParams(alonzoJson("{\"PlutusV1\": null}"));
    assertArrayEquals(empty, nullV1.costModelsCbor());
  }

  @Test
  void aShortVectorIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerAccountingGenesisSeed.alonzoGenesisParams(alonzoJson("{\"PlutusV1\": [7, 11, 13]}")));
  }

  @Test
  void aFullFlatVectorIsAlreadyInWireOrder() {
    StringBuilder flat = new StringBuilder("{\"PlutusV1\": [0");
    for (int i = 1; i < 166; i++) {
      flat.append(',').append(i);
    }
    HardForkPParams.AlonzoGenesisParams params =
        LedgerAccountingGenesisSeed.alonzoGenesisParams(alonzoJson(flat.append("]}").toString()));
    CostModels decoded =
        CostModels.decode(new CborReader(MemorySegment.ofArray(params.costModelsCbor())));
    long[] vector = decoded.forLanguage(CostModels.PLUTUS_V1).orElseThrow();
    assertEquals(166, vector.length);
    for (int i = 0; i < 166; i++) {
      assertEquals(i, vector[i]);
    }
  }

  private static String alonzoJson(String costModelsFragment) {
    return "{"
        + "\"lovelacePerUTxOWord\": 34482,"
        + "\"executionPrices\": {\"prSteps\": {\"numerator\": 721, \"denominator\": 10000000},"
        + " \"prMem\": {\"numerator\": 577, \"denominator\": 10000}},"
        + "\"maxTxExUnits\": {\"exUnitsMem\": 10000000, \"exUnitsSteps\": 10000000000},"
        + "\"maxBlockExUnits\": {\"exUnitsMem\": 50000000, \"exUnitsSteps\": 40000000000},"
        + "\"maxValueSize\": 5000,"
        + "\"collateralPercentage\": 150,"
        + "\"maxCollateralInputs\": 3"
        + (costModelsFragment == null ? "" : ",\"costModels\": " + costModelsFragment)
        + "}";
  }
}
