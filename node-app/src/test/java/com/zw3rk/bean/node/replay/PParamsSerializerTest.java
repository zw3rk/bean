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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.PParamsScalars;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * P3b (#51): serialize the from-genesis {@link PParamsState} to the Conway pparams array. The
 * round-trip through {@link PParamsScalars} proves the serializer's index mapping agrees with the
 * published ledger decoder, so a derived array can be compared correctly against an oracle.
 */
final class PParamsSerializerTest {

  @Test
  void serializeRoundTripsEveryScalarAndProtocolVersion() {
    Map<String, Long> scalars = new LinkedHashMap<>();
    scalars.put("txFeePerByte", 44L);
    scalars.put("txFeeFixed", 155_381L);
    scalars.put("maxBlockBodySize", 90_112L);
    scalars.put("maxTxSize", 16_384L);
    scalars.put("maxBlockHeaderSize", 1_100L);
    scalars.put("stakeAddressDeposit", 2_000_000L);
    scalars.put("stakePoolDeposit", 500_000_000L);
    scalars.put("minPoolCost", 340_000_000L);
    scalars.put("maxValueSize", 5_000L);
    scalars.put("collateralPercentage", 150L);
    scalars.put("maxCollateralInputs", 3L);
    scalars.put("committeeMinSize", 7L);
    scalars.put("committeeMaxTermLength", 146L);
    scalars.put("govActionLifetime", 6L);
    scalars.put("govActionDeposit", 100_000_000_000L);
    scalars.put("dRepDeposit", 500_000_000L);
    scalars.put("dRepActivity", 20L);
    PParamsState state = new PParamsState(scalars, 11, 0);

    byte[] array = PParamsSerializer.toConwayArray(state);
    PParamsScalars decoded = PParamsScalars.decode(array);

    scalars.forEach(
        (key, value) -> assertEquals(value, decoded.scalars().get(key), key + " round-trips"));
    assertEquals(11L, decoded.protocolMajor());
    assertEquals(0L, decoded.protocolMinor());
  }

  @Test
  void derivedScalarsOverrideTheBaseDefaults() {
    // A single scalar differing from the ConwayProtocolParams base is reflected after serialize+decode.
    PParamsState state = new PParamsState(Map.of("govActionDeposit", 1_000_000_000L), 11, 0);
    PParamsScalars decoded = PParamsScalars.decode(PParamsSerializer.toConwayArray(state));
    assertEquals(
        1_000_000_000L, decoded.scalars().get("govActionDeposit"), "overlaid over the base 1e11");
  }
}
