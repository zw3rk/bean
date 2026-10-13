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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * E18: a Shelley genesis whose decentralisation parameter lies outside {@code [0, 1]} is refused
 * when it is parsed, so it never reaches the reward calculation, whose expected block count is
 * {@code floor((1 - d) * f * epochLength)}: a negative {@code d} raises it above the count of a
 * fully decentralised epoch and lowers the pool reward pot with it.
 *
 * <p>cardano-ledger {@code a8202cd7f3}: the genesis reader takes {@code decentralisationParam} as
 * {@code sppD}, a {@code UnitInterval} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:420}; {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:123}), a ratio bounded by {@code 0 % 1}
 * and {@code 1 % 1} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:544-561}). Its
 * JSON reader fails on a negative number ({@code BaseTypes.hs:450}) and on a value outside the
 * bounds ({@code BaseTypes.hs:461-463}, {@code :366-375}). cardano-ledger-conway-1.22.1.0 has the
 * same type and reader ({@code Shelley/Genesis.hs:317}; {@code Shelley/PParams.hs:122}; {@code
 * BaseTypes.hs:509-526, :415, :426-428, :350-359}).
 */
final class Regression_e18_decentralisation_outside_the_unit_interval_is_refused {

  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  /**
   * The failing half, the item's case. Before the fix {@code -1} parsed to the reward parameter
   * {@code -1/1} and {@code -0.5} to {@code -1/2}, and both were written into the seeded protocol
   * array.
   */
  @Test
  void aGenesisWithANegativeDecentralisationParameterIsRefused() {
    for (String d : new String[] {"-1", "-0.5", "-0.0001"}) {
      assertRefused(d);
    }
  }

  /**
   * The failing half, the upper bound of the same reader. Before the fix {@code 2} parsed to the
   * reward parameter {@code 2/1}.
   */
  @Test
  void aGenesisWithADecentralisationParameterAboveOneIsRefused() {
    for (String d : new String[] {"2", "1.5", "1.0001"}) {
      assertRefused(d);
    }
  }

  /**
   * The valid neighbour: both bounds, mainnet's launch value 1 and values between them parse to the
   * same exact ratios as before, in the reward parameters and in the protocol array, and still seed
   * a fold.
   */
  @Test
  void aDecentralisationParameterInsideTheUnitIntervalParsesToTheSameExactRatio() {
    LedgerAccountingProvider.GenesisInputs mainnetLike =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    assertEquals(
        Ratio.ONE,
        LedgerAccountingGenesisSeed.parseShelley(mainnetLike.shelleyJson()).rewardParams().d());

    Object[][] cases = {
      {"0", Ratio.ZERO},
      {"0.0", Ratio.ZERO},
      {"1", Ratio.ONE},
      {"1.0", Ratio.ONE},
      {"0.5", Ratio.of(1L, 2L)},
      {"0.32", Ratio.of(8L, 25L)},
      {"0.8", Ratio.of(4L, 5L)},
    };
    for (Object[] each : cases) {
      String d = (String) each[0];
      Ratio expected = (Ratio) each[1];
      LedgerAccountingProvider.GenesisInputs inputs = inputsWithDecentralisation(d);

      assertEquals(
          expected,
          LedgerAccountingGenesisSeed.parseShelley(inputs.shelleyJson()).rewardParams().d(),
          "decentralisationParam " + d + " in the reward parameters");
      assertEquals(
          expected,
          decentralisationOf(
              LedgerAccountingGenesisSeed.assembleShelleyPParamsArray(inputs.shelleyJson())),
          "decentralisationParam " + d + " in the Shelley protocol array");

      LedgerAccountingProvider.ChainIdentity identity =
          LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
      assertEquals(
          "BYRON",
          LedgerAccountingProvider.fromGenesis(
                  identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7), inputs)
              .state()
              .era(),
          "decentralisationParam " + d + " seeds an accounting fold");
    }
  }

  private static void assertRefused(String d) {
    LedgerAccountingProvider.GenesisInputs inputs = inputsWithDecentralisation(d);

    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerAccountingGenesisSeed.parseShelley(inputs.shelleyJson()),
        "decentralisationParam " + d + " must not parse into reward parameters");
    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerAccountingGenesisSeed.assembleShelleyPParamsArray(inputs.shelleyJson()),
        "decentralisationParam " + d + " must not be written into the Shelley protocol array");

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
            "decentralisationParam " + d + " must not seed an accounting fold");
    assertTrue(refused.getMessage().contains("decentralisationParam"), refused.getMessage());
  }

  /** Index 12 of the 18-field Shelley protocol array: {@code d}, a tag-30 pair. */
  private static Ratio decentralisationOf(byte[] shelleyProtocolArray) {
    CborReader reader = new CborReader(MemorySegment.ofArray(shelleyProtocolArray));
    assertEquals(18L, reader.readArrayHeader());
    for (int index = 0; index < 12; index++) {
      reader.skipValue();
    }
    assertEquals(30L, reader.readTag());
    assertEquals(2L, reader.readArrayHeader());
    return Ratio.of(reader.readUInt(), reader.readUInt());
  }

  private static LedgerAccountingProvider.GenesisInputs inputsWithDecentralisation(String d) {
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    String shelley =
        base.shelleyJson()
            .replace("\"decentralisationParam\": 1,", "\"decentralisationParam\": " + d + ",");
    if (!"1".equals(d)) {
      assertNotEquals(
          base.shelleyJson(), shelley, "the fixture's decentralisationParam was replaced");
    }
    return new LedgerAccountingProvider.GenesisInputs(
        base.byronJson(), shelley, base.alonzoJson(), base.conwayJson(), SCHEDULE);
  }
}
