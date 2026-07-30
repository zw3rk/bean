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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * The bean-index-reachable genesis seed (W1a): parse the Byron→Shelley scalars from the network
 * genesis JSON and seed the accounting {@link LedgerState} exactly as the node's boundary seed does
 * — proven against a tiny hand-built genesis whose answers are known by construction (synthetic
 * ground truth, no external oracle). Negative paths cover malformed / missing genesis fields.
 */
final class GenesisAccountingTest {

  // A minimal shelley-genesis with the scalars the accounting seed reads (Preview-shaped values).
  private static final String SHELLEY_JSON =
      """
      {
        "maxLovelaceSupply": 45000000000000000,
        "epochLength": 86400,
        "activeSlotsCoeff": 0.05,
        "networkId": "Testnet",
        "protocolParams": {
          "rho": 0.003,
          "tau": 0.20,
          "a0": 0.3,
          "nOpt": 150,
          "decentralisationParam": 1,
          "minFeeA": 44,
          "minFeeB": 155381,
          "keyDeposit": 2000000,
          "poolDeposit": 500000000,
          "maxTxSize": 16384
        }
      }
      """;

  // One funded nonAvvm address (30e15) + zero placeholders; empty avvmDistr (a testnet's shape).
  private static final String BYRON_JSON =
      """
      {
        "protocolConsts": { "protocolMagic": 2 },
        "startTime": 1666656000,
        "nonAvvmBalances": {
          "FUNDED": "30000000000000000",
          "ZERO_A": "0",
          "ZERO_B": "0"
        },
        "avvmDistr": {}
      }
      """;

  @Test
  void parsesTheShelleyRewardAndClockScalars() {
    GenesisAccounting.ShelleyParams p = GenesisAccounting.parseShelley(SHELLEY_JSON);
    assertEquals(45_000_000_000_000_000L, p.maxLovelaceSupply());
    assertEquals(86_400L, p.epochLength());
    assertEquals(20L, p.slotCoeffInverse(), "1/f for activeSlotsCoeff 0.05");
    RewardParams rp = p.rewardParams();
    assertEquals(Ratio.of(3, 1000), rp.rho());
    assertEquals(Ratio.of(1, 5), rp.tau(), "0.20 → 1/5");
    assertEquals(Ratio.of(3, 10), rp.a0());
    assertEquals(150L, rp.nOpt());
    assertEquals(Ratio.ONE, rp.d(), "decentralisationParam 1 → 1/1");
  }

  @Test
  void sumsBothByronFundingMapsForTheGenesisTotal() {
    // nonAvvm (30e15) + avvmDistr (empty) = 30e15.
    assertEquals(30_000_000_000_000_000L, GenesisAccounting.parseByronTotalLovelace(BYRON_JSON));
  }

  @Test
  void includesAvvmDistrInTheTotalAndAcceptsNumericBalances() {
    // Mainnet funds via avvmDistr; a balance may be a JSON number rather than a string.
    String byron =
        """
        { "nonAvvmBalances": { "a": "1000" }, "avvmDistr": { "voucher1": 2000, "voucher2": "500" } }
        """;
    assertEquals(3_500L, GenesisAccounting.parseByronTotalLovelace(byron));
  }

  @Test
  void byronWithNoFundingMapsIsZero() {
    assertEquals(0L, GenesisAccounting.parseByronTotalLovelace("{ \"startTime\": 0 }"));
  }

  @Test
  void seedsPotsSnapshotsAndRewardParamsAtEpochZero() {
    LedgerState ls = new LedgerState();
    assertEquals(-1L, ls.currentEpoch(), "unseeded ledger has no epoch");
    GenesisAccounting.ShelleyParams shelley = GenesisAccounting.parseShelley(SHELLEY_JSON);
    long byronTotal = GenesisAccounting.parseByronTotalLovelace(BYRON_JSON);

    GenesisAccounting.seed(ls, shelley, byronTotal);

    assertEquals(0L, ls.currentEpoch(), "seeded at the Byron→Shelley boundary (epoch 0)");
    Pots pots = ls.pots().orElseThrow();
    assertEquals(0L, pots.treasury(), "treasury starts at 0");
    assertEquals(0L, pots.fees(), "fees start at 0");
    // reserves = maxLovelaceSupply − byronTotal = 45e15 − 30e15 = 15e15.
    assertEquals(15_000_000_000_000_000L, pots.reserves());
    assertEquals(
        30_000_000_000_000_000L,
        ls.circulation(shelley.maxLovelaceSupply()).orElseThrow(),
        "circulation = maxSupply − reserves");
    // Byron bootstrap carries no stake → σ starts empty for the next epoch's mark.
    assertTrue(
        ls.poolDistributionForEpoch(1L).map(d -> d.pools().isEmpty()).orElse(true),
        "empty σ at genesis");
  }

  // A shelley-genesis carrying the epoch wall-clock scalars (Preview: 1s slots from 2022-10-25).
  private static final String SHELLEY_TIME_JSON =
      """
      {
        "systemStart": "2022-10-25T00:00:00Z",
        "slotLength": 1,
        "epochLength": 86400,
        "maxLovelaceSupply": 45000000000000000
      }
      """;

  @Test
  void parsesTheEpochWallClock() {
    EpochTime et =
        GenesisAccounting.parseEpochTime(SHELLEY_TIME_JSON, EpochSlots.forNetwork("preview"));
    assertEquals(Instant.parse("2022-10-25T00:00:00Z"), et.systemStart());
    assertEquals(1_000L, et.slotLengthMillis(), "1s slot → 1000ms");
    assertEquals(0L, et.clock().shelleyFirstSlot(), "Preview has no Byron-prefix segment");
    assertEquals(1_000L, et.clock().byronSlotMilliseconds());
    assertEquals(1_000L, et.clock().shelleySlotMilliseconds());
    // Epoch 0 starts at the system start; epoch 1 one 86400-slot day later; end = next start.
    assertEquals(Instant.parse("2022-10-25T00:00:00Z"), et.startOf(0));
    assertEquals(Instant.parse("2022-10-26T00:00:00Z"), et.startOf(1), "firstSlot(1)=86400 × 1s");
    assertEquals(et.startOf(1), et.endOf(0), "epoch end = the next epoch's start");
    assertEquals(Instant.parse("2022-11-04T00:00:00Z"), et.startOf(10));
  }

  @Test
  void rejectsGenesisMissingOrMalformedTimeScalars() {
    // Missing systemStart.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            GenesisAccounting.parseEpochTime(
                "{ \"slotLength\": 1 }", EpochSlots.forNetwork("preview")));
    // systemStart present but not an ISO-8601 instant.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            GenesisAccounting.parseEpochTime(
                "{ \"systemStart\": \"not-a-date\", \"slotLength\": 1 }",
                EpochSlots.forNetwork("preview")));
    // Missing slotLength.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            GenesisAccounting.parseEpochTime(
                "{ \"systemStart\": \"2022-10-25T00:00:00Z\" }", EpochSlots.forNetwork("preview")));
  }

  @Test
  void rejectsMalformedJson() {
    assertThrows(
        IllegalArgumentException.class, () -> GenesisAccounting.parseShelley("{ not json"));
    assertThrows(
        IllegalArgumentException.class,
        () -> GenesisAccounting.parseByronTotalLovelace("{ \"nonAvvmBalances\": "));
  }

  @Test
  void rejectsMissingRequiredShelleyFields() {
    // No maxLovelaceSupply.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            GenesisAccounting.parseShelley(
                "{ \"epochLength\": 86400, \"activeSlotsCoeff\": 0.05,"
                    + " \"protocolParams\": { \"rho\": 0.003, \"tau\": 0.2, \"a0\": 0.3,"
                    + " \"nOpt\": 150, \"decentralisationParam\": 1 } }"));
    // No protocolParams object at all.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            GenesisAccounting.parseShelley(
                "{ \"maxLovelaceSupply\": 1, \"epochLength\": 1, \"activeSlotsCoeff\": 0.05 }"));
  }

  @Test
  void rejectsNonObjectGenesis() {
    assertThrows(IllegalArgumentException.class, () -> GenesisAccounting.parseShelley("[1,2,3]"));
    assertThrows(
        IllegalArgumentException.class, () -> GenesisAccounting.parseByronTotalLovelace("42"));
  }

  // ---- #40: the no-byron-genesis reserves approximation is flagged + un-missable --------------

  @Test
  void seedWithoutByronFlagsReservesApproximateAndWarnsProminently() {
    GenesisAccounting.ShelleyParams shelley = GenesisAccounting.parseShelley(SHELLEY_JSON);
    LedgerState ls = new LedgerState();

    // Capture stderr so we can assert the WARN is emitted (it must be un-missable).
    PrintStream origErr = System.err;
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    GenesisAccounting.SeedResult result;
    try {
      System.setErr(new PrintStream(buf, true, StandardCharsets.UTF_8));
      // OptionalLong.empty() == no --byron-genesis: reserves fall back to maxLovelaceSupply.
      result = GenesisAccounting.seed(ls, shelley, OptionalLong.empty());
    } finally {
      System.setErr(origErr);
    }

    assertTrue(
        result.reservesApproximate(), "reserves are flagged APPROXIMATE without byron-genesis");
    assertEquals(
        45_000_000_000_000_000L,
        result.reserves(),
        "reserves default to the full maxLovelaceSupply");
    assertEquals(
        45_000_000_000_000_000L,
        ls.pots().orElseThrow().reserves(),
        "the seeded pot carries the approximate reserves");
    String warn = buf.toString(StandardCharsets.UTF_8);
    assertTrue(warn.contains("WARNING"), "a prominent WARNING is emitted");
    assertTrue(warn.contains("APPROXIMATE"), "the WARN calls the reserves APPROXIMATE");
    assertTrue(warn.contains("--byron-genesis"), "the WARN names the remedy (--byron-genesis)");
  }

  @Test
  void seedWithByronIsExactAndDoesNotWarn() {
    GenesisAccounting.ShelleyParams shelley = GenesisAccounting.parseShelley(SHELLEY_JSON);
    long byronTotal = GenesisAccounting.parseByronTotalLovelace(BYRON_JSON); // 30e15

    PrintStream origErr = System.err;
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    GenesisAccounting.SeedResult result;
    try {
      System.setErr(new PrintStream(buf, true, StandardCharsets.UTF_8));
      result = GenesisAccounting.seed(new LedgerState(), shelley, OptionalLong.of(byronTotal));
    } finally {
      System.setErr(origErr);
    }

    assertTrue(!result.reservesApproximate(), "reserves are EXACT with byron-genesis");
    // reserves = 45e15 − 30e15 = 15e15.
    assertEquals(15_000_000_000_000_000L, result.reserves(), "exact post-boundary reserves");
    assertTrue(
        buf.toString(StandardCharsets.UTF_8).isEmpty(),
        "no approximation WARN when byron is known");
  }

  @Test
  void parsesTheShelleyEraProtocolParamsForTheFromGenesisServePath() {
    // Task #59: the from-genesis path seeds /network/protocolParams from the shelley-genesis
    // protocolParams block. Only the Shelley-era fields are carried; the later-era fields default
    // to
    // zero / Ratio.ZERO (the reshaper serves them as documented null stubs, not these
    // placeholders).
    ProtocolParams pp = GenesisAccounting.parseShelleyProtocolParams(SHELLEY_JSON);
    assertEquals(44L, pp.minFeeA());
    assertEquals(155_381L, pp.minFeeB());
    assertEquals(2_000_000L, pp.keyDeposit());
    assertEquals(500_000_000L, pp.poolDeposit());
    assertEquals(16_384L, pp.maxTxSize());
    // Later-era fields are ABSENT from a Shelley genesis → the zero/ZERO sentinel.
    assertEquals(0L, pp.coinsPerUtxoByte());
    assertEquals(0L, pp.collateralPercentage());
    assertEquals(0L, pp.maxValSize());
    assertEquals(0L, pp.maxCollateralInputs());
    assertEquals(0L, pp.govActionDeposit());
    assertEquals(Ratio.ZERO, pp.priceMem());
    assertEquals(Ratio.ZERO, pp.priceSteps());
  }

  @Test
  void shelleyProtocolParamsMissingAFeeFieldThrows() {
    // Negative: a genesis whose protocolParams lacks a required Shelley-era fee field is a hard
    // error (the from-genesis seed then stubs the whole surface rather than serve a partial
    // record).
    String noMinFee =
        """
        { "maxLovelaceSupply": 45000000000000000, "epochLength": 86400,
          "activeSlotsCoeff": 0.05,
          "protocolParams": { "minFeeB": 155381, "keyDeposit": 2000000,
                              "poolDeposit": 500000000, "maxTxSize": 16384 } }
        """;
    assertThrows(
        IllegalArgumentException.class,
        () -> GenesisAccounting.parseShelleyProtocolParams(noMinFee));
  }
}
