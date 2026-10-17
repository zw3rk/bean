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
package com.zw3rk.bean.ledger.conway.ndc;

import static com.zw3rk.bean.ledger.conway.ndc.SyntheticLedgerFixtures.ERA;
import static com.zw3rk.bean.ledger.conway.ndc.SyntheticLedgerFixtures.ERA_REF;
import static com.zw3rk.bean.ledger.conway.ndc.SyntheticLedgerFixtures.PARAMS;
import static com.zw3rk.bean.ledger.conway.ndc.SyntheticLedgerFixtures.fixture;
import static com.zw3rk.bean.ledger.conway.ndc.SyntheticLedgerFixtures.paramsRef;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.ndc.FixtureStateBuilder.Built;
import com.zw3rk.bean.ledger.conway.ndc.FixtureStateBuilder.UnsupportedFixture;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Stage 1 of the builder: protocol parameters, era history, horizon, network. Hand-built input. */
final class FixtureStateBuilderTest {

  @TempDir Path tmp;
  Path root;

  @BeforeEach
  void setUp() throws IOException {
    root = SyntheticLedgerFixtures.root(tmp);
  }

  private LedgerFixture ref(long slot, String override) {
    return fixture(root, "preprod", slot, ERA_REF, paramsRef(override));
  }

  private UnsupportedFixture unsupported(LedgerFixture fx, String fragment) {
    UnsupportedFixture e =
        assertThrows(UnsupportedFixture.class, () -> FixtureStateBuilder.build(fx));
    assertTrue(e.getMessage().contains(fragment), e.getMessage());
    return e;
  }

  @Test
  void mapsTheSharedPresetToBeansProtocolParams() {
    Built b = FixtureStateBuilder.build(ref(0, null));
    ProtocolParams p = b.pparams();
    assertEquals(44, p.minFeeA());
    assertEquals(155381, p.minFeeB());
    assertEquals(16384, p.maxTxSize());
    assertEquals(2_000_000, p.keyDeposit());
    assertEquals(500_000_000, p.poolDeposit());
    assertEquals(18, p.eMax());
    assertEquals(4310, p.coinsPerUtxoByte());
    assertEquals(5000, p.maxValSize());
    assertEquals(150, p.collateralPercentage());
    assertEquals(3, p.maxCollateralInputs());
    assertEquals(100_000_000_000L, p.govActionDeposit());
    assertEquals(500_000_000, p.drepDeposit());
    assertEquals(14_000_000, p.maxTxExUnitsMem());
    assertEquals(10_000_000_000L, p.maxTxExUnitsSteps());
    assertEquals(62_000_000, p.maxBlockExUnitsMem());
    assertEquals(20_000_000_000L, p.maxBlockExUnitsSteps());
    assertEquals(90112, p.maxBlockBodySize());
    assertEquals(Ratio.of(15, 1), p.minFeeRefScriptCostPerByte());
    assertEquals(Ratio.of(577, 10000), p.priceMem());
    assertEquals(Ratio.of(721, 10_000_000), p.priceSteps());
    assertEquals(ProtocolParams.MAX_REF_SCRIPT_SIZE_PER_TX_UNSET, p.maxRefScriptSizePerTx());
    // The unset marker makes bean's own constant the cap.
    assertEquals(204_800, p.refScriptSizeCapPerTx());
    assertEquals(10, b.protocolMajor());
    assertEquals(0, b.networkId());
  }

  @Test
  void costModelsLandUnderTheWireLanguageKeys() {
    CostModels cm = FixtureStateBuilder.build(ref(0, null)).pparams().costModels();
    assertArrayEquals(new long[] {1, 2, 3}, cm.forLanguage(CostModels.PLUTUS_V1).orElseThrow());
    assertArrayEquals(new long[] {4, 5}, cm.forLanguage(CostModels.PLUTUS_V2).orElseThrow());
    assertArrayEquals(new long[] {6}, cm.forLanguage(CostModels.PLUTUS_V3).orElseThrow());
  }

  @Test
  void anAbsentCostModelStaysAbsent() {
    String inline = PARAMS.replace("\"plutus_v2\": [4, 5], ", "");
    CostModels cm =
        FixtureStateBuilder.build(fixture(root, "preprod", 0, ERA, inline)).pparams().costModels();
    assertTrue(cm.forLanguage(CostModels.PLUTUS_V2).isEmpty());
    assertTrue(cm.forLanguage(CostModels.PLUTUS_V1).isPresent());
  }

  @Test
  void overridesReachTheParameters() {
    Built b =
        FixtureStateBuilder.build(
            ref(
                0,
                "{\"max_transaction_size\":200,\"version\":{\"major\":11,\"minor\":0},"
                    + "\"min_utxo_deposit_coefficient\":100000000000,\"max_value_size\":1}"));
    assertEquals(200, b.pparams().maxTxSize());
    assertEquals(11, b.protocolMajor());
    assertEquals(100_000_000_000L, b.pparams().coinsPerUtxoByte());
    assertEquals(1, b.pparams().maxValSize());
  }

  @Test
  void horizonIsTheEndOfTheEpochOfThePoint() {
    for (long slot : new long[] {0, 100, 431_999}) {
      Built b = FixtureStateBuilder.build(ref(slot, null));
      assertEquals(432_000, b.horizon().endSlot());
      assertEquals(432_000, b.slotTime().horizon().endSlot());
    }
    assertEquals(864_000, FixtureStateBuilder.build(ref(432_000, null)).horizon().endSlot());
  }

  @Test
  void epochOfSlotFollowsTheEraHistory() {
    Built b = FixtureStateBuilder.build(ref(0, null));
    assertEquals(0, b.epochOfSlot().applyAsLong(0));
    assertEquals(0, b.epochOfSlot().applyAsLong(431_999));
    assertEquals(1, b.epochOfSlot().applyAsLong(432_000));
    assertEquals(7, b.epochOfSlot().applyAsLong(7 * 432_000L + 1));
  }

  @Test
  void networkIds() {
    assertEquals(0, FixtureStateBuilder.networkId("1", "preprod"));
    assertEquals(0, FixtureStateBuilder.networkId("1", "preview"));
    assertEquals(0, FixtureStateBuilder.networkId("1", "testnet_42"));
    assertEquals(1, FixtureStateBuilder.networkId("1", "mainnet"));
    assertThrows(UnsupportedFixture.class, () -> FixtureStateBuilder.networkId("1", "sanchonet"));
    assertEquals(
        1,
        FixtureStateBuilder.build(fixture(root, "mainnet", 0, ERA_REF, paramsRef(null)))
            .networkId());
  }

  // ---- fail closed ----

  @Test
  void aReferenceScriptCapOtherThanBeansIsRefused() {
    unsupported(ref(0, "{\"max_reference_scripts_size\":50}"), "max_reference_scripts_size 50");
  }

  @Test
  void refScriptTierOtherThanBeansIsRefused() {
    String badRange = PARAMS.replace("\"range\": 25600", "\"range\": 100");
    unsupported(fixture(root, "preprod", 0, ERA, badRange), "range 100");
    String badMult =
        PARAMS.replace(
            "\"numerator\": 12, \"denominator\": 10", "\"numerator\": 3, \"denominator\": 2");
    unsupported(fixture(root, "preprod", 0, ERA, badMult), "multiplier");
    // 12/10 is 6/5: accepted (the Ratio is reduced).
    FixtureStateBuilder.build(ref(0, null));
  }

  @Test
  void overridingAKeyBeanDoesNotReadIsRefused() {
    unsupported(ref(0, "{\"min_stake_pool_cost\":1}"), "min_stake_pool_cost");
    unsupported(ref(0, "{\"governance_action_lifetime\":1}"), "governance_action_lifetime");
    unsupported(
        ref(0, "{\"constitutional_committee_min_size\":1}"), "constitutional_committee_min_size");
  }

  @Test
  void onlyAnOpenOneEraConwayHistoryIsSupported() {
    String babbage = ERA.replace("Conway", "Babbage");
    unsupported(fixture(root, "preprod", 0, babbage, paramsRef(null)), "expected Conway");
    String slow = ERA.replace("\"slot_length\": 1000", "\"slot_length\": 20000");
    unsupported(fixture(root, "preprod", 0, slow, paramsRef(null)), "slot length 20000");
    String closed =
        ERA.replace("\"end\": null", "\"end\": {\"time\": 9, \"slot\": 9, \"epoch\": 0}");
    unsupported(fixture(root, "preprod", 0, closed, paramsRef(null)), "not open-ended");
    String two =
        "{\"stability_window\":1,\"eras\":["
            + "{\"start\":{\"time\":0,\"slot\":0,\"epoch\":0},\"end\":{\"time\":10,\"slot\":10,\"epoch\":1},"
            + "\"params\":{\"epoch_size_slots\":10,\"slot_length\":1000,\"era_name\":\"Babbage\"}},"
            + "{\"start\":{\"time\":10,\"slot\":10,\"epoch\":1},\"end\":null,"
            + "\"params\":{\"epoch_size_slots\":10,\"slot_length\":1000,\"era_name\":\"Conway\"}}]}";
    unsupported(fixture(root, "preprod", 12, two, paramsRef(null)), "2 eras");
  }

  @Test
  void aPointBeforeTheEraStartIsRefused() {
    String late =
        ERA.replace(
            "\"start\": {\"time\": 0, \"slot\": 0, \"epoch\": 0}",
            "\"start\": {\"time\": 5000, \"slot\": 5000, \"epoch\": 0}");
    unsupported(fixture(root, "preprod", 10, late, paramsRef(null)), "before the era start");
  }
}
