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
package com.zw3rk.bean.node.genesis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.replay.ConwayGenesisCommittee;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * X33: a genesis threshold is a Haskell {@code UnitInterval}. cardano-ledger a8202cd7f3 {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:438-466} ({@code :403-431} in
 * conway-1.22.1.0): a negative value, more than 19 decimals, and a value outside [0, 1] are
 * refused; exactly 19 decimals are accepted.
 */
final class ConwayGenesisUnitIntervalTest {

  private static String committeeJson(String threshold) {
    return "{ \"committee\": { \"members\": {}, \"threshold\": " + threshold + " } }";
  }

  @Test
  void aThresholdAboveOneIsRefusedByBothParsers() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ConwayGenesisCommittee.parse(committeeJson("{\"numerator\": 3, \"denominator\": 2}")));
    assertThrows(IllegalArgumentException.class, () -> ConwayGenesis.parse(committeeJson("1.5")));
  }

  @Test
  void aNegativeThresholdIsRefused() {
    assertThrows(IllegalArgumentException.class, () -> ConwayGenesis.parse(committeeJson("-0.5")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ConwayGenesisCommittee.parse(committeeJson("{\"numerator\": -1, \"denominator\": 2}")));
  }

  @Test
  void aZeroDenominatorIsRefusedWithAnIllegalArgument() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ConwayGenesisCommittee.parse(committeeJson("{\"numerator\": 0, \"denominator\": 0}")));
  }

  @Test
  void nineteenDecimalsAreAcceptedAndTwentyAreNot() {
    // 1e-19 has 19 decimals: UnitInterval accepts it (maxDecimalsWord64 = 19), 1e-20 is too
    // precise.
    Ratio tiny = ConwayGenesis.unitInterval(1.0e-19);
    assertEquals(
        Ratio.ONE.divide(new Ratio(java.math.BigInteger.TEN.pow(19), java.math.BigInteger.ONE)),
        tiny);
    assertThrows(IllegalArgumentException.class, () -> ConwayGenesis.unitInterval(1.0e-20));
  }

  @Test
  void theValidNeighboursKeepParsingExactly() {
    assertEquals(Ratio.of(67, 100), ConwayGenesis.unitInterval(0.67));
    assertEquals(Ratio.ZERO, ConwayGenesis.unitInterval(0L));
    assertEquals(Ratio.ONE, ConwayGenesis.unitInterval(1L));
    assertEquals(
        Ratio.of(2, 3),
        ConwayGenesisCommittee.parse(committeeJson("{\"numerator\": 2, \"denominator\": 3}"))
            .threshold());
  }

  /** The repository's real genesis files (preprod, preview) parse as they did before. */
  @Test
  void theRealGenesisFilesStillParse() throws IOException {
    for (String net : List.of("preprod", "preview")) {
      String json =
          Files.readString(
              Path.of(
                  "../node-diagnostics/src/main/resources/cost-model/genesis/"
                      + net
                      + "-conway-genesis.json"));
      ConwayGenesis g = ConwayGenesis.parse(json);
      ConwayGenesisCommittee c = ConwayGenesisCommittee.parse(json);
      assertEquals(g.committeeThreshold(), c.threshold(), net);
      assertEquals(Ratio.of(2, 3), g.committeeThreshold(), net);
      assertEquals(Ratio.of(51, 100), g.poolVotingThresholds().get(0), net);
    }
  }
}
