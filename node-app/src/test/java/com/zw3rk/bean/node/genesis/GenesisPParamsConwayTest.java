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
package com.zw3rk.bean.node.genesis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GenesisPParams;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * WB-11: the served parameter array of a Conway-born chain. Fixtures are the real workbench
 * artifacts of a refused profile (plutus, all-zero Shelley..Conway schedule):
 *
 * <ul>
 *   <li>{@code genesis.shelley.json}: protocolVersion major 8, maxBlockBodySize 90112;
 *   <li>{@code genesis.alonzo.json}: the v8-preview PlutusV1 cost model plus execution prices and
 *       limits;
 *   <li>{@code genesis.conway.json}: the inert zero-spec the workbench emits for a null conway
 *       profile section (workbench f94aea5, genesis/zero/genesis/conway.json).
 * </ul>
 *
 * <p>The expectations are read off those files (and the upstream translations {@link
 * GenesisPParams} mirrors), never produced by the code under test. A Conway-born chain serves 31
 * entries (indices 0-30, no Dijkstra tail) whose decoded parameters equal what cardano-node
 * reaches: ledger version 8.0 (the Conway translation carries the Babbage version over) with the
 * genesis cost models.
 */
final class GenesisPParamsConwayTest {

  private static final String DIR = "/genesis/wb11-major8/";

  private static String text(String name) throws Exception {
    try (var in = GenesisPParamsConwayTest.class.getResourceAsStream(DIR + name)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + DIR + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static GenesisPParams.Inputs inputs() throws Exception {
    ShelleyGenesis shelley = ShelleyGenesis.parse(text("genesis.shelley.json"));
    assertEquals(8, shelley.protocolMajor());
    return GenesisParamInputs.parseConway(
        shelley, text("genesis.alonzo.json"), text("genesis.conway.json"));
  }

  @Test
  void conwayBirthServesThirtyOneEntries() throws Exception {
    List<byte[]> entries = GenesisPParams.buildConway(inputs());
    assertEquals(GenesisPParams.CONWAY_WIDTH, entries.size());
    byte[] array = GenesisPParams.toArray(entries);
    long count = new CborReader(MemorySegment.ofArray(array)).readArrayHeader();
    assertEquals(31, count);
  }

  @Test
  void conwayBirthKeepsLedgerVersionEight() throws Exception {
    byte[] array = GenesisPParams.toArray(GenesisPParams.buildConway(inputs()));
    com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion version =
        Enact.protocolVersionOf(array);
    assertEquals(8, version.major());
    assertEquals(java.math.BigInteger.ZERO, version.exactMinor());
  }

  @Test
  void conwayBirthServesGenesisScalarsModelsAndPrices() throws Exception {
    byte[] array = GenesisPParams.toArray(GenesisPParams.buildConway(inputs()));
    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(array);
    assertEquals(90112, pp.maxBlockBodySize());
    assertEquals(16384, pp.maxTxSize());
    assertEquals(14000000, pp.maxTxExUnitsMem());
    assertEquals(10000000000L, pp.maxTxExUnitsSteps());
    assertEquals(150, pp.collateralPercentage());
    // The v8-preview PlutusV1 model survives the translations byte for byte.
    @SuppressWarnings("unchecked")
    List<Object> rawModel =
        (List<Object>)
            ((java.util.Map<String, Object>)
                    ((java.util.Map<String, Object>)
                            com.zw3rk.bean.diagnostics.json.DiagnosticsJson.parse(
                                text("genesis.alonzo.json")))
                        .get("costModels"))
                .get("PlutusV1");
    List<Long> expected = rawModel.stream().map(n -> ((Number) n).longValue()).toList();
    assertEquals(166, expected.size());
    CostModels models = pp.costModels();
    List<Long> served =
        models.forLanguage(CostModels.PLUTUS_V1).map(l -> java.util.Arrays.stream(l).boxed().toList())
            .orElseThrow(() -> new AssertionError("no PlutusV1 model served"));
    assertEquals(expected, served);
    // Execution prices come from the alonzo genesis, not the compiled default.
    assertTrue(pp.priceMem().numerator().signum() > 0, "priceMem must be governed, not zero");
    assertTrue(pp.priceSteps().numerator().signum() > 0, "priceSteps must be governed, not zero");
    // The inert conway genesis contributes governance zeros only.
    assertEquals(0, pp.govActionDeposit());
    assertEquals(0, pp.drepDeposit());
  }

  /**
   * Item 6: a Conway-at-genesis devnet on {@code cardano-node 11.1.3} carries {@code
   * protocolVersion.major = 11} (PV11, the Conway intra-era hard fork) in
   * {@code shelley-genesis.json}. {@link GenesisPParams#buildConway} must preserve that version —
   * {@code query protocol-parameters} serves {@code [11, 0]} — with all Alonzo/Conway cost models
   * and governance params intact. The fixture is the major-8 workbench set with only the version
   * bumped, so any hard-coded {@code [10, 0]} (or a dropped version) fails here.
   */
  @Test
  void conwayBirthPreservesProtocolVersionEleven() throws Exception {
    String shelleyPv11 = text("genesis.shelley.json").replace("\"major\": 8", "\"major\": 11");
    ShelleyGenesis shelley = ShelleyGenesis.parse(shelleyPv11);
    assertEquals(11, shelley.protocolMajor());
    GenesisPParams.Inputs inputs =
        GenesisParamInputs.parseConway(
            shelley, text("genesis.alonzo.json"), text("genesis.conway.json"));
    byte[] array = GenesisPParams.toArray(GenesisPParams.buildConway(inputs));
    com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion version =
        Enact.protocolVersionOf(array);
    assertEquals(11, version.major());
    assertEquals(java.math.BigInteger.ZERO, version.exactMinor());
    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(array);
    assertEquals(90112, pp.maxBlockBodySize());
    assertEquals(14000000, pp.maxTxExUnitsMem());
    assertEquals(10000000000L, pp.maxTxExUnitsSteps());
    List<Long> served =
        pp.costModels()
            .forLanguage(CostModels.PLUTUS_V1)
            .map(l -> java.util.Arrays.stream(l).boxed().toList())
            .orElseThrow(() -> new AssertionError("no PlutusV1 model served"));
    assertEquals(166, served.size(), "the alonzo cost model survives the PV11 build");
    assertEquals(0, pp.govActionDeposit(), "the conway governance seed survives the PV11 build");
    assertEquals(0, pp.drepDeposit());
  }
}
