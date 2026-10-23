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
package com.zw3rk.bean.node.genesis.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * GEN14-1: genesis JSON numbers must parse exactly. {@code DiagnosticsJson} used to decode every
 * fractional number via {@code Double.parseDouble} (and integral overflows the same way), rounding
 * high-precision decimals before {@code ConwayGenesis.unitInterval} / {@code ShelleyGenesis}
 * rationals, while {@code ShelleyGenesis} truncated fractional {@code slotLength} via {@code
 * Number.longValue()} and rejected {@code {numerator, denominator}} rational objects.
 */
final class Regression_gen14_1_fractional_slot_length_and_exact_rationals {

  private static String genesisJson(
      String slotLength, String activeSlotsCoeff, String rho, String tau, String dec) {
    return "{"
        + "\"networkMagic\": 164,"
        + "\"networkId\": \"Testnet\","
        + "\"epochLength\": 21600,"
        + "\"slotLength\": "
        + slotLength
        + ","
        + "\"activeSlotsCoeff\": "
        + activeSlotsCoeff
        + ","
        + "\"securityParam\": 108,"
        + "\"slotsPerKESPeriod\": 129600,"
        + "\"maxKESEvolutions\": 62,"
        + "\"updateQuorum\": 5,"
        + "\"maxLovelaceSupply\": 45000000000000000,"
        + "\"systemStart\": \"2026-08-07T00:00:00Z\","
        + "\"protocolParams\": {"
        + "\"minFeeA\": 44,"
        + "\"minFeeB\": 155381,"
        + "\"maxBlockBodySize\": 65536,"
        + "\"maxTxSize\": 16384,"
        + "\"maxBlockHeaderSize\": 1100,"
        + "\"keyDeposit\": 2000000,"
        + "\"poolDeposit\": 500000000,"
        + "\"eMax\": 18,"
        + "\"nOpt\": 150,"
        + "\"a0\": 0.3,"
        + "\"rho\": "
        + rho
        + ","
        + "\"tau\": "
        + tau
        + ","
        + "\"decentralisationParam\": "
        + dec
        + ","
        + "\"minUTxOValue\": 1000000,"
        + "\"minPoolCost\": 340000000,"
        + "\"protocolVersion\": {\"major\": 10, \"minor\": 0}"
        + "},"
        + "\"genDelegs\": {}"
        + "}";
  }

  // ----- (-) sub-second slotLength keeps millis/micros instead of truncating to 0 -----

  @Test
  void fractionalSlotLengthKeepsMillisAndMicros() {
    ShelleyGenesis g = ShelleyGenesis.parse(genesisJson("0.1", "0.05", "0.003", "0.2", "1.0"));
    assertEquals(0L, g.slotLengthSeconds(), "legacy whole-second view stays truncated");
    assertEquals(100L, g.slotLengthMillis(), "0.1s -> 100ms");
    assertEquals(100_000L, g.slotLengthMicros(), "0.1s -> 100_000us");
  }

  @Test
  void oneAndAHalfSecondSlotLength() {
    ShelleyGenesis g = ShelleyGenesis.parse(genesisJson("1.5", "0.05", "0.003", "0.2", "1.0"));
    assertEquals(1L, g.slotLengthSeconds());
    assertEquals(1_500L, g.slotLengthMillis());
    assertEquals(1_500_000L, g.slotLengthMicros());
  }

  @Test
  void slotLengthAsNumeratorDenominatorMap() {
    ShelleyGenesis g =
        ShelleyGenesis.parse(
            genesisJson("{\"numerator\": 1, \"denominator\": 4}", "0.05", "0.003", "0.2", "1.0"));
    assertEquals(250L, g.slotLengthMillis(), "1/4s -> 250ms");
    assertEquals(250_000L, g.slotLengthMicros());
  }

  // ----- (-) {numerator, denominator} rational objects parse exactly -----

  @Test
  void rationalMapsParseExactly() {
    ShelleyGenesis g =
        ShelleyGenesis.parse(
            genesisJson(
                "1",
                "{\"numerator\": 1, \"denominator\": 20}",
                "{\"numerator\": 3, \"denominator\": 1000}",
                "0.2",
                "1.0"));
    assertEquals(new Ratio(BigInteger.ONE, BigInteger.valueOf(20)), g.activeSlotCoeffRatio());
    assertEquals(0.05, g.activeSlotsCoeff(), 0.0);
    assertEquals(Ratio.of(3, 1000), g.rho());
  }

  @Test
  void thirdActiveSlotsCoeffIsExact() {
    ShelleyGenesis g =
        ShelleyGenesis.parse(
            genesisJson("1", "{\"numerator\": 1, \"denominator\": 3}", "0.003", "0.2", "1.0"));
    assertEquals(new Ratio(BigInteger.ONE, BigInteger.valueOf(3)), g.activeSlotCoeffRatio());
  }

  @Test
  void zeroDenominatorIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ShelleyGenesis.parse(
                genesisJson("1", "0.05", "{\"numerator\": 1, \"denominator\": 0}", "0.2", "1.0")));
  }

  // ----- (-) 20-digit decimals survive without double rounding -----

  @Test
  void twentyDigitDecimalRationalsStayExact() {
    // 20 decimal places: far past the ~15-17 significant digits a double carries, so the old
    // Double-based parse rounded the tail away.
    String precise20 = "0.12345678901234567890";
    ShelleyGenesis g = ShelleyGenesis.parse(genesisJson("1", "0.05", precise20, "0.2", "1.0"));
    assertEquals(
        new Ratio(new BigInteger("12345678901234567890"), BigInteger.TEN.pow(20)), g.rho());
    // ConwayGenesis.unitInterval additionally pins numerators/denominators to Word64, so its
    // exactness case uses 19 decimal places (still past double precision).
    String precise19 = "0.1234567890123456789";
    assertEquals(
        new Ratio(new BigInteger("1234567890123456789"), BigInteger.TEN.pow(19)),
        ConwayGenesis.unitInterval(DiagnosticsJson.parse(precise19)));
  }

  // ----- (+) standard values parse identically -----

  @Test
  void standardIntegerSlotLengthParsesIdentically() {
    ShelleyGenesis g = ShelleyGenesis.parse(genesisJson("1", "0.05", "0.003", "0.2", "1.0"));
    assertEquals(1L, g.slotLengthSeconds());
    assertEquals(1_000L, g.slotLengthMillis());
    assertEquals(1_000_000L, g.slotLengthMicros());
    assertEquals(Ratio.of(1, 20), g.activeSlotCoeffRatio());
    assertEquals(Ratio.of(3, 1000), g.rho());
    assertEquals(Ratio.of(1, 5), g.tau());
    assertEquals(Ratio.of(3, 10), g.a0());
    assertEquals(Ratio.of(1, 1), g.decentralisationRatio());
    assertEquals(20L, g.slotCoeffInverse());
    assertEquals(Ratio.of(3, 1000), g.rewardParams().rho());
    assertEquals(Ratio.of(1, 1), g.rewardParams().d());
    assertEquals(1_786_060_800_000L, g.systemStartEpochMillis());
  }

  @Test
  void previewFixtureParsesIdentically() throws Exception {
    String json;
    try (var in =
        ShelleyGenesis.class.getResourceAsStream("/genesis/preview-shelley-genesis.json")) {
      if (in == null) {
        throw new IllegalStateException("fixture /genesis/preview-shelley-genesis.json not found");
      }
      json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    ShelleyGenesis g = ShelleyGenesis.parse(json);
    assertEquals(1L, g.slotLengthSeconds());
    assertEquals(1_000L, g.slotLengthMillis());
    assertEquals(1_000_000L, g.slotLengthMicros());
    assertEquals(Ratio.of(1, 20), g.activeSlotCoeffRatio());
    assertEquals(Ratio.of(3, 1000), g.rewardParams().rho());
    assertEquals(Ratio.of(1, 5), g.rewardParams().tau());
    assertEquals(Ratio.of(3, 10), g.rewardParams().a0());
    var pp = g.initialPParams();
    assertEquals(44L, pp.minFeeA());
    assertEquals(155_381L, pp.minFeeB());
    assertEquals(18L, pp.eMax());
    assertEquals(150L, pp.nOpt());
    assertEquals(1_000_000L, pp.minUTxOValue());
    assertEquals(340_000_000L, pp.minPoolCost());
    assertEquals(6, pp.protocolMajor());
  }

  @Test
  void diagnosticsJsonNumberTypes() {
    assertInstanceOf(BigDecimal.class, DiagnosticsJson.parse("0.1"));
    assertEquals(new BigDecimal("0.1"), DiagnosticsJson.parse("0.1"));
    assertEquals(
        new BigDecimal("123456789012345678901.0"),
        DiagnosticsJson.parse("123456789012345678901.0"));
    assertEquals(1L, DiagnosticsJson.parse("1"));
    // The documented integral-overflow fallback stays Double (pinned by DiagnosticsJsonTest).
    assertInstanceOf(Double.class, DiagnosticsJson.parse("99999999999999999999999999"));
    assertThrows(IllegalArgumentException.class, () -> DiagnosticsJson.parse("-"));
  }
}
