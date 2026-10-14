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

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * V7: the accounting seed refuses an active-slot coefficient that is not the reciprocal of a whole
 * number. It stored the truncated quotient of one by the coefficient, so {@code 0.15} became an
 * inverse of 6 and the reward update expected {@code epochLength / 6} blocks where the chain
 * expects {@code epochLength * 3 / 20}.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:127-129}: {@code
 * expectedBlocks = floor ((1 - d) * unboundRational (activeSlotVal asc) * slotsPerEpoch)}, with the
 * coefficient as the exact rational of the genesis, and {@code eta = blocksMade % expectedBlocks}
 * ({@code :138}). {@code cardano-ledger-conway-1.22.1.0} has the same text at the same lines.
 * Upstream accepts any coefficient in {@code (0, 1]}; the provider's configuration carries it as
 * the whole number {@code 1 / f}, so a coefficient with no such form is refused here, as {@code
 * PraosParams.rewardSlotCoeffInverse} refuses it for the node.
 */
final class Regression_v7_active_slot_coefficient_must_be_a_reciprocal {

  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  // ---- fails before the fix ------------------------------------------------------------------

  /**
   * {@code 0.15} is 3/20: the seed read it as an inverse of 6. So did {@code 0.3} (3), {@code 0.4}
   * (2), {@code 0.75} (1) and {@code 0.03} (33).
   */
  @Test
  void aCoefficientThatIsNotAReciprocalIsRefused() {
    for (String coefficient : List.of("0.15", "0.3", "0.4", "0.75", "0.03")) {
      IllegalArgumentException refused =
          assertThrows(
              IllegalArgumentException.class,
              () -> LedgerAccountingGenesisSeed.parseShelley(shelleyWith(coefficient)),
              "activeSlotsCoeff " + coefficient);
      assertTrue(refused.getMessage().contains("activeSlotsCoeff"), refused.getMessage());
    }
  }

  /** No configuration makes a provider of such a genesis: not the truncated inverse either. */
  @Test
  void noProviderIsSeededFromSuchAGenesis() {
    LedgerAccountingProvider.GenesisInputs fixture =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    LedgerAccountingProvider.GenesisInputs inputs =
        new LedgerAccountingProvider.GenesisInputs(
            fixture.byronJson(),
            shelleyWith("0.15"),
            fixture.alonzoJson(),
            fixture.conwayJson(),
            SCHEDULE);
    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    for (long inverse : new long[] {6L, 7L, 20L}) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              LedgerAccountingProvider.fromGenesis(
                  identity,
                  new LedgerAccountingProvider.Configuration(
                      45_000_000_000_000_000L, inverse, 86_400L, 7),
                  inputs),
          "slotCoefficientInverse " + inverse);
    }
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /** A reciprocal seeds its exact inverse, as before. */
  @Test
  void aReciprocalCoefficientSeedsItsInverse() {
    Map<String, Long> inverses =
        Map.of("0.05", 20L, "0.1", 10L, "0.2", 5L, "0.25", 4L, "0.5", 2L, "1", 1L, "1.0", 1L);
    inverses.forEach(
        (coefficient, inverse) ->
            assertEquals(
                inverse,
                LedgerAccountingGenesisSeed.parseShelley(shelleyWith(coefficient))
                    .slotCoeffInverse(),
                "activeSlotsCoeff " + coefficient));
  }

  private static String shelleyWith(String coefficient) {
    String fixture =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE).shelleyJson();
    if (coefficient.equals("0.05")) {
      return fixture;
    }
    String shelley =
        fixture.replace("\"activeSlotsCoeff\": 0.05", "\"activeSlotsCoeff\": " + coefficient);
    assertNotEquals(fixture, shelley, "the coefficient was replaced");
    return shelley;
  }
}
