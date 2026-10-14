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
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * L4: a ratio of the genesis (the Shelley {@code rho}, {@code tau}, {@code a0}, {@code
 * decentralisationParam} and {@code activeSlotsCoeff}, the Conway voting thresholds) is the exact
 * rational of its JSON decimal. The seed rebuilt it from the {@code double} of that decimal, whose
 * shortest spelling of {@code 1e-18} is {@code 1.0E-18}: scale 19, and ten to the 19th does not fit
 * the signed 64-bit denominator it was formed in, so a unit-interval value the ledger reads as
 * {@code 1 % 10^18} stopped the seed with an {@code ArithmeticException}. A decimal with more
 * significant digits than a {@code double} holds was read as its rounding.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: these fields are {@code UnitInterval}, {@code
 * NonNegativeInterval} and {@code PositiveUnitInterval} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:117-123}; {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:311}; {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:306-310, :396-405}), read from a JSON
 * number by {@code fromScientificBoundedRatioWord64} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:445-466}): the normalised decimal {@code
 * coeff × 10^exp10} is refused when negative, when {@code exp10 < -19} ("too precise") or {@code
 * exp10 > 19} ("too big"), and otherwise is the reduced rational {@code coeff % 10^-exp10} or
 * {@code coeff × 10^exp10 % 1}, refused when either reduced term exceeds {@code maxBound :: Word64}
 * ({@code fromRationalBoundedRatio}, {@code :349-361}) or the value leaves the type's bounds.
 * cardano-ledger-conway-1.22.1.0 has the same reader ({@code BaseTypes.hs:403-431, :333-345}).
 */
final class Regression_l4_genesis_ratios_are_read_from_the_exact_decimal {

  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);

  private static final Ratio TEN_TO_MINUS_18 = new Ratio(BigInteger.ONE, BigInteger.TEN.pow(18));

  // ---- fails before the fix ------------------------------------------------------------------

  /** {@code 1e-18} for each Shelley ratio parses to {@code 1/10^18} and still seeds a fold. */
  @Test
  void aShelleyRatioOfTenToTheMinusEighteenSeeds() {
    String[][] fields = {{"rho", "0.003"}, {"tau", "0.20"}, {"a0", "0.3"}};
    for (String[] field : fields) {
      LedgerAccountingProvider.GenesisInputs inputs = shelleyWith(field[0], field[1], "1e-18");
      RewardParams parsed =
          LedgerAccountingGenesisSeed.parseShelley(inputs.shelleyJson()).rewardParams();
      Ratio taken =
          switch (field[0]) {
            case "rho" -> parsed.rho();
            case "tau" -> parsed.tau();
            default -> parsed.a0();
          };
      assertEquals(TEN_TO_MINUS_18, taken, field[0]);
      RewardParams written =
          SnapshotLoader.rewardParamsFromArray(
              LedgerAccountingGenesisSeed.assembleShelleyPParamsArray(inputs.shelleyJson()));
      assertEquals(
          TEN_TO_MINUS_18,
          switch (field[0]) {
            case "rho" -> written.rho();
            case "tau" -> written.tau();
            default -> written.a0();
          },
          field[0] + " in the protocol array");
      assertSeeds(inputs, field[0]);
    }
    LedgerAccountingProvider.GenesisInputs d = shelleyWith("decentralisationParam", "1", "1e-18");
    assertEquals(
        TEN_TO_MINUS_18,
        LedgerAccountingGenesisSeed.parseShelley(d.shelleyJson()).rewardParams().d());
    assertSeeds(d, "decentralisationParam");
  }

  /** An active-slot coefficient of {@code 1e-18} is the reciprocal of {@code 10^18}. */
  @Test
  void anActiveSlotCoefficientOfTenToTheMinusEighteenIsItsReciprocal() {
    LedgerAccountingProvider.GenesisInputs inputs =
        shelleyWith("activeSlotsCoeff", "0.05", "1e-18");
    assertEquals(
        1_000_000_000_000_000_000L,
        LedgerAccountingGenesisSeed.parseShelley(inputs.shelleyJson()).slotCoeffInverse());
    assertEquals(
        TEN_TO_MINUS_18,
        LedgerAccountingGenesisSeed.parsePreConwayConfig(inputs.shelleyJson()).activeSlotCoeff());
  }

  /** A Conway voting threshold of {@code 1e-18}, as the committee threshold already reads it. */
  @Test
  void aConwayVotingThresholdOfTenToTheMinusEighteenSeeds() {
    LedgerAccountingProvider.GenesisInputs base =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    String conway =
        base.conwayJson()
            .replace("\"committeeNormal\": 0.52", "\"committeeNormal\": 1e-18")
            .replace("\"treasuryWithdrawal\": 0.70", "\"treasuryWithdrawal\": 1E-18");
    assertNotEquals(base.conwayJson(), conway);
    var params = LedgerAccountingGenesisSeed.conwayGenesisParams(conway);
    assertEquals(TEN_TO_MINUS_18, params.poolVotingThresholds().get(1));
    assertEquals(TEN_TO_MINUS_18, params.dRepVotingThresholds().get(9));
    assertSeeds(
        new LedgerAccountingProvider.GenesisInputs(
            base.byronJson(), base.shelleyJson(), base.alonzoJson(), conway, SCHEDULE),
        "thresholds");
  }

  /**
   * The decimal is read exactly: a spelling with more digits than a {@code double} holds is that
   * many digits, not its rounding ({@code 0.30000000000000001} was read as {@code 3/10}), and one
   * more precise than nineteen decimals is refused as the ledger refuses it ({@code
   * 0.1000000000000000000001} was read as {@code 1/10}).
   */
  @Test
  void theDecimalIsReadExactlyWithinTheLedgersPrecision() {
    assertEquals(
        new Ratio(BigInteger.valueOf(30_000_000_000_000_001L), BigInteger.TEN.pow(17)),
        LedgerAccountingGenesisSeed.parseShelley(
                shelleyWith("rho", "0.003", "0.30000000000000001").shelleyJson())
            .rewardParams()
            .rho());
    assertEquals(
        new Ratio(BigInteger.ONE, BigInteger.TEN.pow(19)),
        LedgerAccountingGenesisSeed.parseShelley(shelleyWith("tau", "0.20", "1e-19").shelleyJson())
            .rewardParams()
            .tau(),
        "nineteen decimals is the ledger's limit");
    for (String value : List.of("0.1000000000000000000001", "1e-20")) {
      IllegalArgumentException refused =
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  LedgerAccountingGenesisSeed.parseShelley(
                      shelleyWith("rho", "0.003", value).shelleyJson()),
              "rho " + value);
      assertTrue(refused.getMessage().contains("'rho'"), refused.getMessage());
    }
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /**
   * The spellings the fixture and the real networks use read to the same ratios as before, and a
   * whole pledge influence of ten million or more stays that number over one.
   */
  @Test
  void theUsualSpellingsReadToTheSameRatios() {
    LedgerAccountingProvider.GenesisInputs fixture =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    LedgerAccountingGenesisSeed.ShelleyParams shelley =
        LedgerAccountingGenesisSeed.parseShelley(fixture.shelleyJson());
    assertEquals(Ratio.of(3L, 1000L), shelley.rewardParams().rho());
    assertEquals(Ratio.of(1L, 5L), shelley.rewardParams().tau());
    assertEquals(Ratio.of(3L, 10L), shelley.rewardParams().a0());
    assertEquals(Ratio.ONE, shelley.rewardParams().d());
    assertEquals(20L, shelley.slotCoeffInverse());
    assertEquals(
        Ratio.of(1L, 20L),
        LedgerAccountingGenesisSeed.parsePreConwayConfig(fixture.shelleyJson()).activeSlotCoeff());
    assertEquals(
        Ratio.of(51L, 100L),
        LedgerAccountingGenesisSeed.conwayGenesisParams(fixture.conwayJson())
            .poolVotingThresholds()
            .get(0));
    for (String a0 : List.of("1e7", "1.0E7", "10000000", "9000000000000000000")) {
      assertEquals(
          new Ratio(new BigDecimal(a0).toBigIntegerExact(), BigInteger.ONE),
          LedgerAccountingGenesisSeed.parseShelley(shelleyWith("a0", "0.3", a0).shelleyJson())
              .rewardParams()
              .a0(),
          "a0 " + a0);
    }
  }

  private static void assertSeeds(LedgerAccountingProvider.GenesisInputs inputs, String what) {
    assertEquals(
        "BYRON",
        LedgerAccountingProvider.fromGenesis(
                LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs),
                LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7),
                inputs)
            .state()
            .era(),
        what + " seeds an accounting fold");
  }

  /** The fixture genesis with one Shelley field respelled. */
  private static LedgerAccountingProvider.GenesisInputs shelleyWith(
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
