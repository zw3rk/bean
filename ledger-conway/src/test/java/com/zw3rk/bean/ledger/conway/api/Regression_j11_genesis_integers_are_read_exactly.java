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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * J11: a whole-number field of the Shelley genesis spelled with a decimal point or an exponent is
 * read as the number it names, or refused. The seed kept {@code BigDecimal.longValue()} of such a
 * spelling: the fraction was dropped and a magnitude past the signed 64-bit range kept its low 64
 * bits, and that residue became a deposit in the protocol array or the maximum supply the reserves
 * are taken from.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: the Shelley genesis reader takes {@code
 * maxLovelaceSupply} and {@code updateQuorum} as {@code Word64} and {@code epochLength} as {@code
 * EpochSize} ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:313, :317-318}, read
 * at {@code :494-512}), and the protocol parameters as {@code Word32}/{@code Word16} sizes, {@code
 * CompactForm Coin} deposits and fees ({@code newtype CompactCoin Word64} with its {@code
 * FromJSON}, {@code libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:148-150}) and {@code Coin}
 * ({@code Integer}, {@code Coin.hs:93-106}) ({@code Shelley/PParams.hs:98-131}, read at {@code
 * Genesis.hs:403-425}). aeson 2.2 reads a bounded word with {@code toBoundedInteger}, which fails
 * on a fraction and out of range, and an {@code Integer} with {@code floatingOrInteger}, which
 * fails on a fraction; both take {@code 2e6} as the whole number it names. cardano-ledger-conway
 * 1.22.1.0 reads the same types ({@code Genesis.hs:216-222}, read at {@code :300-321, :391-409};
 * {@code Shelley/PParams.hs:97-130}; {@code Coin.hs:91-104, :144-146}). bean holds these values in
 * a signed 64-bit integer; a whole number beyond it is refused, as its plain spelling already was.
 */
final class Regression_j11_genesis_integers_are_read_exactly {

  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  // ---- fails before the fix ------------------------------------------------------------------

  /**
   * A deposit with a fraction: {@code 2000000.9} was written into the protocol array as {@code
   * 2000000}, and the provider seeded.
   */
  @Test
  void aFractionalDepositIsRefused() {
    String[][] cases = {
      {"keyDeposit", "2000000", "2000000.9"},
      {"poolDeposit", "500000000", "500000000.5"},
      {"minFeeA", "44", "44.25"},
      {"maxTxSize", "16384", "16384.1"},
      {"nOpt", "150", "150.7"},
    };
    for (String[] each : cases) {
      String field = each[0];
      LedgerAccountingProvider.GenesisInputs inputs = inputsWith(field, each[1], each[2]);
      String what = field + " " + each[2];

      IllegalArgumentException array =
          assertThrows(
              IllegalArgumentException.class,
              () -> LedgerAccountingGenesisSeed.assembleShelleyPParamsArray(inputs.shelleyJson()),
              what + " must not be written into the Shelley protocol array");
      assertTrue(array.getMessage().contains("'" + field + "'"), array.getMessage());

      IllegalArgumentException seed =
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  LedgerAccountingProvider.fromGenesis(
                      identity(inputs),
                      LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
                      inputs),
              what + " must not seed an accounting fold");
      assertTrue(seed.getMessage().contains("'" + field + "'"), seed.getMessage());
    }
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerAccountingGenesisSeed.parseShelleyProtocolParams(
                inputsWith("keyDeposit", "2000000", "2000000.9").shelleyJson()));
  }

  /**
   * The maximum supply spelled {@code 1.8446744073709551716e19}, which is {@code 2^64 + 100}: the
   * seed read it as {@code 100}, a configuration of 100 matched it, and the reserves were seeded as
   * 100 less the genesis outputs. A fractional supply was truncated to the fixture's supply and
   * matched the fixture's configuration.
   */
  @Test
  void aMaximumSupplyThatIsNotAWholeSignedWordIsRefused() {
    String fixture = "45000000000000000";
    for (String supply :
        new String[] {"1.8446744073709551716e19", "4.50000000000000009e16", "9.3e18", "1e19"}) {
      LedgerAccountingProvider.GenesisInputs inputs =
          inputsWith("maxLovelaceSupply", fixture, supply);
      IllegalArgumentException parse =
          assertThrows(
              IllegalArgumentException.class,
              () -> LedgerAccountingGenesisSeed.parseShelley(inputs.shelleyJson()),
              "maxLovelaceSupply " + supply);
      assertTrue(parse.getMessage().contains("'maxLovelaceSupply'"), parse.getMessage());
      for (long configured : new long[] {100L, 45_000_000_000_000_000L}) {
        assertThrows(
            IllegalArgumentException.class,
            () ->
                LedgerAccountingProvider.fromGenesis(
                    identity(inputs),
                    new LedgerAccountingProvider.Configuration(configured, 20L, 86_400L, 7),
                    inputs),
            "maxLovelaceSupply " + supply + " with a configured supply of " + configured);
      }
    }
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerAccountingGenesisSeed.parseShelley(
                inputsWith("epochLength", "86400", "86400.5").shelleyJson()));
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /**
   * A whole number spelled with an exponent or a zero fraction reads as that number, as before and
   * as aeson reads it: the protocol array, the parameters and the whole seed are those of the plain
   * spelling.
   */
  @Test
  void aWholeNumberInAnySpellingReadsAsThatNumber() {
    LedgerAccountingProvider.GenesisInputs plain =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    byte[] plainArray =
        LedgerAccountingGenesisSeed.assembleShelleyPParamsArray(plain.shelleyJson());
    byte[] plainSeed = seedBytes(plain);
    for (String deposit : new String[] {"2e6", "2.0E6", "2000000.0", "2000000.000", "20e5"}) {
      LedgerAccountingProvider.GenesisInputs inputs = inputsWith("keyDeposit", "2000000", deposit);
      assertArrayEquals(
          plainArray,
          LedgerAccountingGenesisSeed.assembleShelleyPParamsArray(inputs.shelleyJson()),
          "keyDeposit " + deposit);
      assertEquals(
          2_000_000L,
          LedgerAccountingGenesisSeed.parseShelleyProtocolParams(inputs.shelleyJson()).keyDeposit(),
          "keyDeposit " + deposit);
    }
    for (String supply : new String[] {"4.5e16", "4.5E+16", "45000000000000000.0"}) {
      LedgerAccountingProvider.GenesisInputs inputs =
          inputsWith("maxLovelaceSupply", "45000000000000000", supply);
      assertEquals(
          45_000_000_000_000_000L,
          LedgerAccountingGenesisSeed.parseShelley(inputs.shelleyJson()).maxLovelaceSupply(),
          "maxLovelaceSupply " + supply);
      assertArrayEquals(plainSeed, seedBytes(inputs), "maxLovelaceSupply " + supply);
    }
  }

  private static byte[] seedBytes(LedgerAccountingProvider.GenesisInputs inputs) {
    return LedgerAccountingGenesisSeed.encode(
        LedgerAccountingGenesisSeed.seed(
            "BYRON",
            inputs.byronJson(),
            inputs.shelleyJson(),
            inputs.alonzoJson(),
            inputs.conwayJson(),
            LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
            new LedgerAccountingPreConwayState.EpochSchedule(0L, 0L, 86_400L, 86_400L)));
  }

  private static LedgerAccountingProvider.ChainIdentity identity(
      LedgerAccountingProvider.GenesisInputs inputs) {
    return LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
  }

  /** The fixture genesis with one whole-number field respelled. */
  private static LedgerAccountingProvider.GenesisInputs inputsWith(
      String field, String fixtureValue, String value) {
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    String fixtureLine = "\"" + field + "\": " + fixtureValue + ",";
    assertTrue(base.shelleyJson().contains(fixtureLine), "the fixture spells " + fixtureLine);
    String shelley = base.shelleyJson().replace(fixtureLine, "\"" + field + "\": " + value + ",");
    assertNotEquals(base.shelleyJson(), shelley, "the fixture's " + field + " was replaced");
    return new LedgerAccountingProvider.GenesisInputs(
        base.byronJson(), shelley, base.alonzoJson(), base.conwayJson(), SCHEDULE);
  }
}
