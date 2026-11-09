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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * ZD76-ZD79: genesis scalars and rationals are validated the way upstream's {@code FromJSON}
 * does, instead of being zero-filled, truncated or accepted out of range into the from-genesis
 * governance and reward seeds.
 */
final class Regression_zd76_zd79_genesis_values_are_validated {

  private static final String POOL_GROUP =
      "{\"motionNoConfidence\":0.51,\"committeeNormal\":0.51,\"committeeNoConfidence\":0.51,"
          + "\"hardForkInitiation\":0.51,\"ppSecurityGroup\":0.51}";
  private static final String DREP_GROUP =
      "{\"motionNoConfidence\":0.67,\"committeeNormal\":0.67,\"committeeNoConfidence\":0.6,"
          + "\"updateToConstitution\":0.75,\"hardForkInitiation\":0.6,\"ppNetworkGroup\":0.67,"
          + "\"ppEconomicGroup\":0.67,\"ppTechnicalGroup\":0.67,\"ppGovGroup\":0.75,"
          + "\"treasuryWithdrawal\":0.67}";

  private static String doc(String scalars) {
    return "{\"poolVotingThresholds\":"
        + POOL_GROUP
        + ",\"dRepVotingThresholds\":"
        + DREP_GROUP
        + (scalars.isEmpty() ? "" : "," + scalars)
        + "}";
  }

  private static final String ALL =
      "\"committeeMinSize\":7,\"committeeMaxTermLength\":146,\"govActionLifetime\":6,"
          + "\"govActionDeposit\":100000000000,\"dRepDeposit\":500000000,\"dRepActivity\":20";

  // ZD76

  @Test
  void aCompleteDocumentParsesWithItsScalars() {
    ConwayGenesis g = ConwayGenesis.parse(doc(ALL));
    assertEquals(7, g.committeeMinSize());
    assertEquals(100_000_000_000L, g.govActionDeposit());
    assertTrue(g.ratifyCapable());
  }

  @Test
  void aDocumentWithThresholdsButWithoutTheScalarsIsRefused() {
    assertThrows(IllegalArgumentException.class, () -> ConwayGenesis.parse(doc("")));
    assertThrows(
        IllegalArgumentException.class,
        () -> ConwayGenesis.parse(doc(ALL.replace("\"dRepDeposit\":500000000,", ""))));
  }

  @Test
  void theNarrowerLifetimeOnlyDocumentStillParses() {
    ConwayGenesis g = ConwayGenesis.parse("{\"govActionLifetime\":6}");
    assertEquals(6, g.govActionLifetime());
  }

  @Test
  void theAlternativeCommitteeMinSizeSpellingStillCounts() {
    ConwayGenesis g = ConwayGenesis.parse(doc(ALL.replace("committeeMinSize", "minCommitteeSize")));
    assertEquals(7, g.committeeMinSize());
  }

  // ZD77

  @Test
  void aFractionalRationalTermIsRefusedNotTruncated() {
    assertThrows(
        IllegalArgumentException.class,
        () -> ConwayGenesis.unitInterval(rational("0.5", "1")));
    assertThrows(
        IllegalArgumentException.class,
        () -> ConwayGenesis.unitInterval(rational("1", "2.5")));
  }

  @Test
  void aWholeRationalStillParsesExactly() {
    Ratio half = ConwayGenesis.unitInterval(rational("1", "2"));
    assertEquals(new Ratio(BigInteger.ONE, BigInteger.TWO), half);
  }

  private static Object rational(String num, String den) {
    return com.zw3rk.bean.diagnostics.json.DiagnosticsJson.parse(
        "{\"numerator\":" + num + ",\"denominator\":" + den + "}");
  }

  // ZD78

  @Test
  void aNegativeScalarIsRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () -> ConwayGenesis.parse(doc(ALL.replace("\"dRepDeposit\":500000000", "\"dRepDeposit\":-1"))));
    assertThrows(
        IllegalArgumentException.class,
        () -> ConwayGenesis.parse("{\"govActionLifetime\":-1}"));
  }

  @Test
  void aFractionalOrNonNumericScalarIsRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () -> ConwayGenesis.parse(doc(ALL.replace("\"dRepActivity\":20", "\"dRepActivity\":2.5"))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ConwayGenesis.parse(
                doc(ALL.replace("\"dRepActivity\":20", "\"dRepActivity\":\"20\""))));
  }

  // ZD79

  private static final String POOL = "6f1b079433f84acb8e4cc5faebae582d2e3fd7eeb13ee7111be91c9b";
  private static final String REWARD = "3fee4e5565080db996687d2f57c4b44e8ffe0870c4cbb2251fe26e15";

  private static String shelley(String pledge, String cost, String margin) {
    return "{\"staking\":{\"pools\":{\""
        + POOL
        + "\":{\"pledge\":"
        + pledge
        + ",\"cost\":"
        + cost
        + ",\"margin\":"
        + margin
        + ",\"rewardAccount\":{\"credential\":{\"keyHash\":\""
        + REWARD
        + "\"}},\"owners\":[]}}}}";
  }

  @Test
  void anInRangePoolIsSeeded() {
    assertTrue(
        ShelleyGenesisInjection.stakePoolParameters(shelley("0", "340000000", "0.05"))
            .containsKey(POOL));
    assertTrue(
        ShelleyGenesisInjection.stakePoolParameters(shelley("0", "0", "1")).containsKey(POOL));
  }

  @Test
  void aMarginAboveOneOrBelowZeroIsRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () -> ShelleyGenesisInjection.stakePoolParameters(shelley("0", "0", "1.5")));
    assertThrows(
        IllegalArgumentException.class,
        () -> ShelleyGenesisInjection.stakePoolParameters(shelley("0", "0", "2")));
    assertThrows(
        IllegalArgumentException.class,
        () -> ShelleyGenesisInjection.stakePoolParameters(shelley("0", "0", "-0.5")));
  }

  @Test
  void aNegativePledgeOrCostIsRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () -> ShelleyGenesisInjection.stakePoolParameters(shelley("-1", "0", "0.1")));
    assertThrows(
        IllegalArgumentException.class,
        () -> ShelleyGenesisInjection.stakePoolParameters(shelley("0", "-5", "0.1")));
  }
}
