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

import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import org.junit.jupiter.api.Test;

/**
 * A20: a Shelley genesis whose pledge influence {@code a0} is a whole number of ten million or more
 * seeds the accounting fold with that whole number over one.
 *
 * <p>cardano-ledger {@code a8202cd7f3}: the genesis reader takes {@code a0} as a {@code
 * NonNegativeInterval} ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:417}; {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:117}), a ratio bounded by {@code 0 % 1}
 * and {@code maxBound % 1} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:469-486}). Its JSON reader takes a
 * number with a positive decimal exponent as {@code coeff * 10 ^ exp10 % 1} ({@code
 * BaseTypes.hs:438-459}, the branch at {@code :454-456}), so {@code 10000000} is {@code 10000000 %
 * 1}. cardano-ledger-conway-1.22.1.0 has the same reader ({@code Shelley/Genesis.hs:314}; {@code
 * Shelley/PParams.hs:116}; {@code BaseTypes.hs:434-451}; {@code :403-424}, the branch at {@code
 * :419-421}).
 */
final class Regression_a20_whole_pledge_influence_of_ten_million_seeds {

  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  /**
   * The failing half. Before the fix each of these stopped the parse with an {@code
   * ArithmeticException}: the decimal spelling of the number carries a negative scale ({@code
   * 1.0E7} is {@code 10 × 10^6}), and the ratio's denominator was computed as ten to that scale.
   */
  @Test
  void aWholePledgeInfluenceOfTenMillionOrMoreSeedsAsThatNumberOverOne() {
    String[][] cases = {
      {"10000000", "10000000"},
      {"1.0E7", "10000000"},
      {"1e7", "10000000"},
      {"20000000", "20000000"},
      {"123000000", "123000000"},
      {"9000000000000000000", "9000000000000000000"},
    };
    for (String[] each : cases) {
      String a0 = each[0];
      Ratio expected = Ratio.of(Long.parseLong(each[1]), 1L);
      LedgerAccountingProvider.GenesisInputs inputs = inputsWithA0(a0);

      assertEquals(
          expected,
          LedgerAccountingGenesisSeed.parseShelley(inputs.shelleyJson()).rewardParams().a0(),
          "a0 " + a0 + " in the reward parameters");
      assertEquals(
          expected,
          SnapshotLoader.rewardParamsFromArray(
                  LedgerAccountingGenesisSeed.assembleShelleyPParamsArray(inputs.shelleyJson()))
              .a0(),
          "a0 " + a0 + " in the Shelley protocol array");

      LedgerAccountingProvider.ChainIdentity identity =
          LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
      assertEquals(
          "BYRON",
          LedgerAccountingProvider.fromGenesis(
                  identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7), inputs)
              .state()
              .era(),
          "a0 " + a0 + " seeds an accounting fold");
    }
  }

  /**
   * The valid neighbour: mainnet's 0.3, the largest whole number below ten million, the first whole
   * number above it (whose decimal spelling has a scale of zero) and two fractions parse to the
   * same exact ratios as before, in the reward parameters and in the protocol array.
   */
  @Test
  void aPledgeInfluenceThatAlreadyParsedKeepsItsExactRatio() {
    LedgerAccountingProvider.GenesisInputs mainnetLike =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    assertEquals(
        Ratio.of(3L, 10L),
        LedgerAccountingGenesisSeed.parseShelley(mainnetLike.shelleyJson()).rewardParams().a0());

    Object[][] cases = {
      {"9999999", Ratio.of(9_999_999L, 1L)},
      {"10000001", Ratio.of(10_000_001L, 1L)},
      {"12345678.5", Ratio.of(24_691_357L, 2L)},
      {"1.5", Ratio.of(3L, 2L)},
      {"0", Ratio.ZERO},
    };
    for (Object[] each : cases) {
      String a0 = (String) each[0];
      Ratio expected = (Ratio) each[1];
      LedgerAccountingProvider.GenesisInputs inputs = inputsWithA0(a0);

      assertEquals(
          expected,
          LedgerAccountingGenesisSeed.parseShelley(inputs.shelleyJson()).rewardParams().a0(),
          "a0 " + a0 + " in the reward parameters");
      assertEquals(
          expected,
          SnapshotLoader.rewardParamsFromArray(
                  LedgerAccountingGenesisSeed.assembleShelleyPParamsArray(inputs.shelleyJson()))
              .a0(),
          "a0 " + a0 + " in the Shelley protocol array");
    }
  }

  private static LedgerAccountingProvider.GenesisInputs inputsWithA0(String a0) {
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    String shelley = base.shelleyJson().replace("\"a0\": 0.3,", "\"a0\": " + a0 + ",");
    assertNotEquals(base.shelleyJson(), shelley, "the fixture's a0 was replaced");
    return new LedgerAccountingProvider.GenesisInputs(
        base.byronJson(), shelley, base.alonzoJson(), base.conwayJson(), SCHEDULE);
  }
}
