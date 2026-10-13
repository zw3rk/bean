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
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import org.junit.jupiter.api.Test;

/**
 * J9: a Shelley genesis whose pledge influence {@code a0} is negative is refused when it is parsed,
 * so it never reaches the reward calculation, which divides the reward pot by {@code 1 + a0}.
 *
 * <p>cardano-ledger {@code a8202cd7f3}: {@code sppA0} is a {@code NonNegativeInterval} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:117}), a ratio bounded below by {@code 0
 * % 1} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:469-486}), and its JSON
 * reader fails on a negative number ({@code BaseTypes.hs:438-453}, {@code coeff < 0 = failWith
 * "negative"} at {@code :450}). cardano-ledger-conway-1.22.1.0 has the same type and reader ({@code
 * Shelley/PParams.hs:116}; {@code BaseTypes.hs:434-451}; {@code :403-418}, the refusal at {@code
 * :415}).
 */
final class Regression_j9_negative_pledge_influence_is_refused {

  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  /**
   * The failing half. Before the fix {@code -0.5} parsed to the reward parameter {@code -1/2} and
   * {@code -1} to {@code -1}, and both were written into the seeded protocol array.
   */
  @Test
  void aGenesisWithANegativePledgeInfluenceIsRefused() {
    for (String a0 : new String[] {"-0.5", "-1", "-0.0001"}) {
      LedgerAccountingProvider.GenesisInputs inputs = inputsWithA0(a0);

      assertThrows(
          IllegalArgumentException.class,
          () -> LedgerAccountingGenesisSeed.parseShelley(inputs.shelleyJson()),
          "a0 " + a0 + " must not parse into reward parameters");
      assertThrows(
          IllegalArgumentException.class,
          () -> LedgerAccountingGenesisSeed.assembleShelleyPParamsArray(inputs.shelleyJson()),
          "a0 " + a0 + " must not be written into the Shelley protocol array");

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
              "a0 " + a0 + " must not seed an accounting fold");
      assertTrue(refused.getMessage().contains("a0"), refused.getMessage());
    }
  }

  /**
   * The valid neighbour: the lower bound 0 and mainnet's 0.3 parse to the same exact ratios as
   * before, in the reward parameters and in the protocol array, and still seed a fold.
   */
  @Test
  void aNonNegativePledgeInfluenceParsesToTheSameExactRatio() {
    LedgerAccountingProvider.GenesisInputs mainnetLike =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    assertEquals(
        Ratio.of(3L, 10L),
        LedgerAccountingGenesisSeed.parseShelley(mainnetLike.shelleyJson()).rewardParams().a0());
    assertEquals(
        Ratio.of(3L, 10L),
        SnapshotLoader.rewardParamsFromArray(
                LedgerAccountingGenesisSeed.assembleShelleyPParamsArray(mainnetLike.shelleyJson()))
            .a0());

    for (String zero : new String[] {"0", "0.0", "-0.0"}) {
      LedgerAccountingProvider.GenesisInputs inputs = inputsWithA0(zero);
      assertEquals(
          Ratio.ZERO,
          LedgerAccountingGenesisSeed.parseShelley(inputs.shelleyJson()).rewardParams().a0(),
          "a0 " + zero);
      assertEquals(
          Ratio.ZERO,
          SnapshotLoader.rewardParamsFromArray(
                  LedgerAccountingGenesisSeed.assembleShelleyPParamsArray(inputs.shelleyJson()))
              .a0(),
          "a0 " + zero);
      LedgerAccountingProvider.ChainIdentity identity =
          LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
      assertEquals(
          "BYRON",
          LedgerAccountingProvider.fromGenesis(
                  identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7), inputs)
              .state()
              .era());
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
