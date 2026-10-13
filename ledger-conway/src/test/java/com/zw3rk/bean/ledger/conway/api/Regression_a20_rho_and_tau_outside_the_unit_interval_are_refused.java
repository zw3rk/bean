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
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import org.junit.jupiter.api.Test;

/**
 * A20, the neighbours of {@code a0}: a Shelley genesis whose monetary expansion {@code rho} or
 * treasury cut {@code tau} lies outside {@code [0, 1]} is refused when it is parsed. The three
 * fields share one number-to-ratio conversion; taking a whole {@code a0} of ten million or more
 * must not make that conversion take such a {@code rho} or {@code tau} too.
 *
 * <p>cardano-ledger {@code a8202cd7f3}: the genesis reader takes {@code rho} and {@code tau} as
 * {@code sppRho} and {@code sppTau}, both a {@code UnitInterval} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:418-419}; {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:119, :121}), a ratio bounded by {@code 0
 * % 1} and {@code 1 % 1} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:544-561}). Its JSON reader fails on a
 * negative number ({@code BaseTypes.hs:450}) and on a value outside the bounds ({@code
 * BaseTypes.hs:461-463}, {@code :349-375}). cardano-ledger-conway-1.22.1.0 has the same types and
 * reader ({@code Shelley/Genesis.hs:315-316}; {@code Shelley/PParams.hs:118, :120}; {@code
 * BaseTypes.hs:509-526, :415, :426-428, :333-359}).
 */
final class Regression_a20_rho_and_tau_outside_the_unit_interval_are_refused {

  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  private static final String[] FIELDS = {"rho", "tau"};

  /**
   * The failing half, the spellings the {@code a0} fix opened: a whole number of ten million or
   * more. Before that fix each stopped the parse; with it and without the range check each parsed
   * to that whole number over one and was written into the seeded protocol array.
   */
  @Test
  void aWholeRhoOrTauOfTenMillionOrMoreIsRefused() {
    for (String field : FIELDS) {
      for (String value :
          new String[] {"10000000", "1.0E7", "1e7", "20000000", "9000000000000000000"}) {
        assertRefused(field, value);
      }
    }
  }

  /**
   * The failing half, the rest of the range. Before the fix {@code 2} parsed to the reward
   * parameter {@code 2/1} and {@code -1} to {@code -1/1}.
   */
  @Test
  void aRhoOrTauAboveOneOrBelowZeroIsRefused() {
    for (String field : FIELDS) {
      for (String value :
          new String[] {"2", "1.5", "1.0001", "10000001", "-1", "-0.5", "-0.0001"}) {
        assertRefused(field, value);
      }
    }
  }

  /**
   * The valid neighbour: mainnet's {@code rho} 0.003 and {@code tau} 0.2, both bounds and values
   * between them parse to the same exact ratios as before, in the reward parameters and in the
   * protocol array, and still seed a fold. The other field keeps the fixture's value.
   */
  @Test
  void aRhoOrTauInsideTheUnitIntervalParsesToTheSameExactRatio() {
    LedgerAccountingProvider.GenesisInputs mainnetLike =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    RewardParams mainnetLikeParams =
        LedgerAccountingGenesisSeed.parseShelley(mainnetLike.shelleyJson()).rewardParams();
    assertEquals(Ratio.of(3L, 1000L), mainnetLikeParams.rho());
    assertEquals(Ratio.of(1L, 5L), mainnetLikeParams.tau());

    Object[][] cases = {
      {"0.003", Ratio.of(3L, 1000L)},
      {"0.0030", Ratio.of(3L, 1000L)},
      {"0.2", Ratio.of(1L, 5L)},
      {"0.20", Ratio.of(1L, 5L)},
      {"0.1", Ratio.of(1L, 10L)},
      {"0.5", Ratio.of(1L, 2L)},
      {"0", Ratio.ZERO},
      {"0.0", Ratio.ZERO},
      {"1", Ratio.ONE},
      {"1.0", Ratio.ONE},
    };
    for (String field : FIELDS) {
      boolean isRho = "rho".equals(field);
      for (Object[] each : cases) {
        String value = (String) each[0];
        Ratio expected = (Ratio) each[1];
        LedgerAccountingProvider.GenesisInputs inputs = inputsWith(field, value);
        String what = field + " " + value;

        RewardParams parsed =
            LedgerAccountingGenesisSeed.parseShelley(inputs.shelleyJson()).rewardParams();
        assertEquals(expected, isRho ? parsed.rho() : parsed.tau(), what + " in reward parameters");
        assertEquals(
            isRho ? Ratio.of(1L, 5L) : Ratio.of(3L, 1000L),
            isRho ? parsed.tau() : parsed.rho(),
            what + " leaves the other field as the fixture has it");

        RewardParams written =
            SnapshotLoader.rewardParamsFromArray(
                LedgerAccountingGenesisSeed.assembleShelleyPParamsArray(inputs.shelleyJson()));
        assertEquals(
            expected,
            isRho ? written.rho() : written.tau(),
            what + " in the Shelley protocol array");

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

  private static void assertRefused(String field, String value) {
    LedgerAccountingProvider.GenesisInputs inputs = inputsWith(field, value);
    String what = field + " " + value;

    IllegalArgumentException parse =
        assertThrows(
            IllegalArgumentException.class,
            () -> LedgerAccountingGenesisSeed.parseShelley(inputs.shelleyJson()),
            what + " must not parse into reward parameters");
    assertTrue(parse.getMessage().contains("shelley-genesis: " + field), parse.getMessage());

    IllegalArgumentException array =
        assertThrows(
            IllegalArgumentException.class,
            () -> LedgerAccountingGenesisSeed.assembleShelleyPParamsArray(inputs.shelleyJson()),
            what + " must not be written into the Shelley protocol array");
    assertTrue(array.getMessage().contains("shelley-genesis: " + field), array.getMessage());

    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    IllegalArgumentException seed =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                LedgerAccountingProvider.fromGenesis(
                    identity,
                    LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
                    inputs),
            what + " must not seed an accounting fold");
    assertTrue(seed.getMessage().contains("shelley-genesis: " + field), seed.getMessage());
  }

  /** The fixture genesis with one of {@code rho} (0.003) and {@code tau} (0.20) respelled. */
  private static LedgerAccountingProvider.GenesisInputs inputsWith(String field, String value) {
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    String fixtureValue = "rho".equals(field) ? "0.003" : "0.20";
    String fixtureLine = "\"" + field + "\": " + fixtureValue + ",";
    assertTrue(base.shelleyJson().contains(fixtureLine), "the fixture spells " + fixtureLine);
    String shelley = base.shelleyJson().replace(fixtureLine, "\"" + field + "\": " + value + ",");
    if (!fixtureValue.equals(value)) {
      assertNotEquals(base.shelleyJson(), shelley, "the fixture's " + field + " was replaced");
    }
    return new LedgerAccountingProvider.GenesisInputs(
        base.byronJson(), shelley, base.alonzoJson(), base.conwayJson(), SCHEDULE);
  }
}
