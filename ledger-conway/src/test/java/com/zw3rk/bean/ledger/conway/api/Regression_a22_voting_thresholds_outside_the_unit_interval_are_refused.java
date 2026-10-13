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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A22: a Conway genesis whose pool or DRep voting threshold lies outside {@code [0, 1]} is refused
 * when it is parsed, so it is never installed as the bar a vote ratio of at most one is compared
 * with.
 *
 * <p>cardano-ledger {@code a8202cd7f3}: every field of {@code PoolVotingThresholds} and {@code
 * DRepVotingThresholds} is a {@code UnitInterval} ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:306-310, :396-405}) read from the genesis
 * JSON by name ({@code PParams.hs:348-356, :433-446}; {@code :1083-1088}). A {@code UnitInterval}
 * is a ratio bounded by {@code 0 % 1} and {@code 1 % 1} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:544-561}); its JSON reader fails on a
 * negative number ({@code BaseTypes.hs:450}) and on a value outside the bounds ({@code
 * BaseTypes.hs:461-463}, {@code :366-375}). cardano-ledger-conway-1.22.1.0 has the same types and
 * reader ({@code Conway/PParams.hs:304-308, :394-403, :346-354, :431-444, :1081-1086}; {@code
 * BaseTypes.hs:509-526, :415, :426-428, :350-359}).
 */
final class Regression_a22_voting_thresholds_outside_the_unit_interval_are_refused {

  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  /** Each threshold of the shared fixture: its group, its name and its spelling there. */
  private static final String[][] THRESHOLDS = {
    {"poolVotingThresholds", "motionNoConfidence", "0.51"},
    {"poolVotingThresholds", "committeeNormal", "0.52"},
    {"poolVotingThresholds", "committeeNoConfidence", "0.53"},
    {"poolVotingThresholds", "hardForkInitiation", "0.54"},
    {"poolVotingThresholds", "ppSecurityGroup", "0.55"},
    {"dRepVotingThresholds", "motionNoConfidence", "0.61"},
    {"dRepVotingThresholds", "committeeNormal", "0.62"},
    {"dRepVotingThresholds", "committeeNoConfidence", "0.63"},
    {"dRepVotingThresholds", "updateToConstitution", "0.64"},
    {"dRepVotingThresholds", "hardForkInitiation", "0.65"},
    {"dRepVotingThresholds", "ppNetworkGroup", "0.66"},
    {"dRepVotingThresholds", "ppEconomicGroup", "0.67"},
    {"dRepVotingThresholds", "ppTechnicalGroup", "0.68"},
    {"dRepVotingThresholds", "ppGovGroup", "0.69"},
    {"dRepVotingThresholds", "treasuryWithdrawal", "0.70"},
  };

  /**
   * The failing half. Before the fix {@code 2} parsed to the threshold {@code 2/1} and {@code -0.5}
   * to {@code -1/2}, in every one of the fifteen positions, and the genesis seeded a fold.
   */
  @Test
  void aVotingThresholdAboveOneOrBelowZeroIsRefused() {
    for (String[] threshold : THRESHOLDS) {
      for (String outside : new String[] {"2", "1.01", "-0.5", "-1"}) {
        String what = threshold[0] + "." + threshold[1] + " " + outside;
        LedgerAccountingProvider.GenesisInputs inputs =
            inputsWithThreshold(threshold[1], threshold[2], outside);

        IllegalArgumentException unparsed =
            assertThrows(
                IllegalArgumentException.class,
                () -> LedgerAccountingGenesisSeed.conwayGenesisParams(inputs.conwayJson()),
                what + " must not parse into Conway genesis parameters");
        assertTrue(unparsed.getMessage().contains(threshold[0]), unparsed.getMessage());
        assertTrue(unparsed.getMessage().contains(threshold[1]), unparsed.getMessage());

        LedgerAccountingProvider.ChainIdentity identity =
            LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
        IllegalArgumentException refused =
            assertThrows(
                IllegalArgumentException.class,
                () ->
                    LedgerAccountingProvider.fromGenesis(
                        identity,
                        LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
                        inputs),
                what + " must not seed an accounting fold");
        assertTrue(refused.getMessage().contains(threshold[1]), refused.getMessage());
      }
    }
  }

  /**
   * The valid neighbour: the fixture's thresholds install the same exact ratios in ledger order,
   * and both bounds of the interval, 0 and 1, are taken in every position and still seed a fold.
   */
  @Test
  void aVotingThresholdInsideTheUnitIntervalInstallsTheSameExactRatio() {
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    var installed = LedgerAccountingGenesisSeed.conwayGenesisParams(base.conwayJson());
    assertEquals(
        List.of(
            Ratio.of(51L, 100L),
            Ratio.of(52L, 100L),
            Ratio.of(53L, 100L),
            Ratio.of(54L, 100L),
            Ratio.of(55L, 100L)),
        installed.poolVotingThresholds());
    assertEquals(
        List.of(
            Ratio.of(61L, 100L),
            Ratio.of(62L, 100L),
            Ratio.of(63L, 100L),
            Ratio.of(64L, 100L),
            Ratio.of(65L, 100L),
            Ratio.of(66L, 100L),
            Ratio.of(67L, 100L),
            Ratio.of(68L, 100L),
            Ratio.of(69L, 100L),
            Ratio.of(70L, 100L)),
        installed.dRepVotingThresholds());

    Object[][] bounds = {
      {"0", Ratio.ZERO}, {"0.0", Ratio.ZERO}, {"1", Ratio.ONE}, {"1.0", Ratio.ONE},
    };
    for (int position = 0; position < THRESHOLDS.length; position++) {
      String[] threshold = THRESHOLDS[position];
      for (Object[] bound : bounds) {
        String what = threshold[0] + "." + threshold[1] + " " + bound[0];
        LedgerAccountingProvider.GenesisInputs inputs =
            inputsWithThreshold(threshold[1], threshold[2], (String) bound[0]);
        var params = LedgerAccountingGenesisSeed.conwayGenesisParams(inputs.conwayJson());
        Ratio taken =
            position < 5
                ? params.poolVotingThresholds().get(position)
                : params.dRepVotingThresholds().get(position - 5);
        assertEquals(bound[1], taken, what);

        LedgerAccountingProvider.ChainIdentity identity =
            LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
        assertEquals(
            "BYRON",
            LedgerAccountingProvider.fromGenesis(
                    identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7), inputs)
                .state()
                .era(),
            what + " seeds an accounting fold");
      }
    }
  }

  private static LedgerAccountingProvider.GenesisInputs inputsWithThreshold(
      String name, String fixtureSpelling, String replacement) {
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    String field = "\"" + name + "\": ";
    String conway = base.conwayJson().replace(field + fixtureSpelling, field + replacement);
    assertNotEquals(base.conwayJson(), conway, "the fixture's " + name + " was replaced");
    return new LedgerAccountingProvider.GenesisInputs(
        base.byronJson(), base.shelleyJson(), base.alonzoJson(), conway, SCHEDULE);
  }
}
