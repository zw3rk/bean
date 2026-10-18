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

import com.zw3rk.bean.ledger.conway.HardForkPParams;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (POOL): a from-genesis parameter set carries {@code minPoolCost} from the Shelley genesis
 * {@code protocolParams}, so {@code StakePoolCostTooLowPOOL} (cardano-ledger {@code a8202cd7f3},
 * {@code Shelley/Rules/Pool.hs:252-261}) is armed from genesis and not only once a served Conway
 * array has been decoded. Two routes build such a set: the direct genesis parse ({@code
 * parseShelleyProtocolParams}, which used the 5-argument compatibility constructor and so left the
 * minimum unset) and the Shelley array the provider seeds, translated through the hard-fork
 * boundaries to the Conway layout and decoded by {@code SnapshotLoader.protocolParamsFromArray}.
 */
final class Regression_ndc4_from_genesis_min_pool_cost {

  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  /** The fixture genesis' {@code minPoolCost}. */
  private static final long GENESIS_MIN_POOL_COST = 340_000_000L;

  /** (+) The direct genesis parse carries the genesis minimum; it was unset before. */
  @Test
  void theGenesisParseCarriesMinPoolCost() {
    LedgerAccountingProvider.GenesisInputs inputs =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    ProtocolParams params =
        LedgerAccountingGenesisSeed.parseShelleyProtocolParams(inputs.shelleyJson());
    assertEquals(GENESIS_MIN_POOL_COST, params.minPoolCost());
    assertNotEquals(ProtocolParams.MIN_POOL_COST_UNSET, params.minPoolCost());
    // The other fields are those the 5-argument constructor already produced.
    assertEquals(2_000_000L, params.keyDeposit());
    assertEquals(500_000_000L, params.poolDeposit());
  }

  /** (+) A different genesis value is carried, not a constant. */
  @Test
  void aDifferentGenesisValueIsCarried() {
    LedgerAccountingProvider.GenesisInputs inputs =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    String shelley =
        inputs.shelleyJson().replace("\"minPoolCost\": 340000000", "\"minPoolCost\": 170000000");
    assertNotEquals(inputs.shelleyJson(), shelley);
    assertEquals(
        170_000_000L,
        LedgerAccountingGenesisSeed.parseShelleyProtocolParams(shelley).minPoolCost());
  }

  /** (-) A genesis without {@code minPoolCost} is refused, not read as the unset zero. */
  @Test
  void aGenesisWithoutMinPoolCostIsRefused() {
    LedgerAccountingProvider.GenesisInputs inputs =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    String shelley =
        inputs.shelleyJson().replace("\"minPoolCost\": 340000000", "\"minPoolCostX\": 340000000");
    assertNotEquals(inputs.shelleyJson(), shelley);
    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerAccountingGenesisSeed.parseShelleyProtocolParams(shelley));
  }

  /**
   * (+) The seeded Shelley array, translated Shelley -> Allegra -> Mary -> Alonzo -> Babbage ->
   * Conway, decodes to a parameter set carrying the same minimum: the array route is armed too.
   */
  @Test
  void theTranslatedConwayArrayCarriesMinPoolCost() {
    LedgerAccountingProvider.GenesisInputs inputs =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    byte[] shelley = LedgerAccountingGenesisSeed.assembleShelleyPParamsArray(inputs.shelleyJson());
    byte[] allegra = HardForkPParams.shelleyToAllegra(shelley);
    byte[] mary = HardForkPParams.allegraToMary(allegra);
    byte[] alonzo =
        HardForkPParams.maryToAlonzo(
            mary, LedgerAccountingGenesisSeed.alonzoGenesisParams(inputs.alonzoJson()));
    byte[] babbage = HardForkPParams.alonzoToBabbage(alonzo);
    byte[] conway =
        HardForkPParams.babbageToConway(
            babbage, LedgerAccountingGenesisSeed.conwayGenesisParams(inputs.conwayJson()));
    ProtocolParams params = SnapshotLoader.protocolParamsFromArray(conway);
    assertEquals(GENESIS_MIN_POOL_COST, params.minPoolCost());
    assertTrue(params.poolDeposit() > 0L);
  }
}
