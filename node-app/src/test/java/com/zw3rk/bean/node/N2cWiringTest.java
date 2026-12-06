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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Wiring test for {@link N2cWiring} — the N2C query dispatcher promoted out of {@link
 * FullNodeMain#main} (REUSE-3). Covers the snapshot-less (from-genesis) shape: no snapshot state,
 * so the query state is chain-derived and {@code snapshotQueryState} is null, but the dispatcher a
 * cardano-cli talks to is still wired.
 */
final class N2cWiringTest {

  @Test
  void snapshotlessWiresAChainDerivedDispatcherWithNoSnapshotState(@TempDir Path dbDir)
      throws Exception {
    ChainDb chainDb = new ChainDb(new ImmutableDb(dbDir.resolve("immutable")), 2160);
    ChainDbChainReader reader = new ChainDbChainReader(chainDb, false, new PendingHeaderBuffer());

    N2cWiring.QueryDispatch dispatch =
        N2cWiring.buildQueryDispatch(
            /* snapshotStateBytes= */ null, /* snapshotUtxo= */ null, reader, 2L, chainDb);

    assertNull(
        dispatch.snapshotQueryState(),
        "no snapshot ⇒ no SnapshotNodeQueryState (the governance/pv enactors stay disarmed)");
    assertNotNull(dispatch.queries(), "the N2C query dispatcher is wired even from genesis");

    chainDb.close();
  }

  @Test
  void conwayGenesisCostModelsReachLocalQueriesAndTheMempool(@TempDir Path dir) throws Exception {
    // Model an epoch-zero Conway profile using complete genesis inputs already in the testkit.
    for (String name :
        Set.of("shelley-genesis.json", "alonzo-genesis.json", "conway-genesis.json")) {
      try (var fixture = getClass().getResourceAsStream("/genesis/live-d68984be/" + name)) {
        String json = new String(fixture.readAllBytes(), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve(name), json.replace("\"major\": 12", "\"major\": 10"));
      }
    }
    Path shelleyFile = dir.resolve("shelley-genesis.json");
    ShelleyGenesis shelley = ShelleyGenesis.parse(Files.readString(shelleyFile));
    assertEquals(10L, shelley.protocolMajor());

    FromGenesisParamFollower.Built inputs =
        FromGenesisParamFollower.buildConway(shelleyFile, shelley);
    assertNotNull(inputs.state(), inputs.why());
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    assertTrue(FullNodeMain.armFromGenesisMempool(mempool, new HashMap<>(), shelley, 0));
    FromGenesisParamFollower follower = FromGenesisParamFollower.arm(inputs, mempool, true);
    assertNotNull(follower);

    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      var reader = new ChainDbChainReader(db, false, new PendingHeaderBuffer());
      var dispatch = N2cWiring.buildQueryDispatch(null, null, reader, shelley.networkMagic(), db);
      LedgerStage.bindConwayParameters(
          follower, dispatch.chainQueryState(), EpochSchedule.fromGenesis(600));
      byte[] query = HexFormat.of().parseHex("8200820082068103");
      byte[] result = dispatch.queries().answer(query);
      var wrapped = new CborReader(MemorySegment.ofArray(result));
      assertEquals(1L, wrapped.readArrayHeader(), "QueryIfCurrent Conway succeeded");
      byte[] served = wrapped.readRawItem().toArray(ValueLayout.JAVA_BYTE);

      assertEquals(10L, Enact.protocolVersionOf(served).major());
      var parameters = SnapshotLoader.protocolParamsFromArray(served);
      CostModels models = parameters.costModels();
      assertEquals(Set.of(0, 1, 2), models.byLanguage().keySet());
      assertEquals(332, models.byLanguage().get(CostModels.PLUTUS_V1).length);
      assertEquals(332, models.byLanguage().get(CostModels.PLUTUS_V2).length);
      assertEquals(350, models.byLanguage().get(CostModels.PLUTUS_V3).length);
      assertEquals(parameters, mempool.publishedProtocolParams());
    }
  }

  /**
   * v8-preview readiness (ci-bench-plutus): a workbench overlay that starts at shelley major 8 and
   * is Conway from the first block builds the Conway parameter state — {@code GetCurrentPParams}
   * then serves the file's PlutusV1 model instead of the empty-costModels default that made
   * {@code tx-generator} exit with {@code cost model unavailable for: PlutusScriptV1}.
   *
   * <p>The alonzo fixture is preview-shaped (a named {@code PlutusV1} map, no {@code extraConfig})
   * at the v8 length: every parameter the build knows, canonical spellings.
   */
  @Test
  void v8PreviewCostModelsReachLocalQueriesAndTheMempool(@TempDir Path dir) throws Exception {
    Files.writeString(
        dir.resolve("shelley-genesis.json"),
        getFixture("shelley-genesis.json").replace("\"major\": 12", "\"major\": 8"));
    Files.writeString(dir.resolve("alonzo-genesis.json"), v8AlonzoWithoutExtraConfig());
    Files.writeString(dir.resolve("conway-genesis.json"), getFixture("conway-genesis.json"));
    Path shelleyFile = dir.resolve("shelley-genesis.json");
    ShelleyGenesis shelley = ShelleyGenesis.parse(Files.readString(shelleyFile));
    assertEquals(8L, shelley.protocolMajor());

    FromGenesisParamFollower.Built inputs =
        FromGenesisParamFollower.buildConway(shelleyFile, shelley);
    assertNotNull(inputs.state(), inputs.why());
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    assertTrue(FullNodeMain.armFromGenesisMempool(mempool, new HashMap<>(), shelley, 0));
    FromGenesisParamFollower follower = FromGenesisParamFollower.arm(inputs, mempool, true);
    assertNotNull(follower);

    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      var reader = new ChainDbChainReader(db, false, new PendingHeaderBuffer());
      var dispatch = N2cWiring.buildQueryDispatch(null, null, reader, shelley.networkMagic(), db);
      LedgerStage.bindConwayParameters(
          follower, dispatch.chainQueryState(), EpochSchedule.fromGenesis(600));
      byte[] query = HexFormat.of().parseHex("8200820082068103");
      byte[] result = dispatch.queries().answer(query);
      var wrapped = new CborReader(MemorySegment.ofArray(result));
      assertEquals(1L, wrapped.readArrayHeader(), "QueryIfCurrent Conway succeeded");
      byte[] served = wrapped.readRawItem().toArray(ValueLayout.JAVA_BYTE);

      assertEquals(8L, Enact.protocolVersionOf(served).major());
      var parameters = SnapshotLoader.protocolParamsFromArray(served);
      CostModels models = parameters.costModels();
      assertEquals(Set.of(0, 2), models.byLanguage().keySet());
      long[] v1 = models.byLanguage().get(CostModels.PLUTUS_V1);
      assertEquals(332, v1.length);
      List<?> want = v8V1Values();
      for (int i = 0; i < v1.length; i++) {
        assertEquals(((Number) want.get(i)).longValue(), v1[i], "PlutusV1 param " + i);
      }
      assertEquals(251, models.byLanguage().get(CostModels.PLUTUS_V3).length);
      assertEquals(parameters, mempool.publishedProtocolParams());
    }
  }

  private static String getFixture(String name) throws Exception {
    try (var fixture = N2cWiringTest.class.getResourceAsStream("/genesis/live-d68984be/" + name)) {
      assertNotNull(fixture, name);
      return new String(fixture.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /**
   * The v8-preview alonzo shape from the live fixture: the base {@code PlutusV1} as a 332-entry
   * named map (canonical spellings, the fixture's {@code extraConfig} values) and no {@code
   * extraConfig} section.
   */
  private static String v8AlonzoWithoutExtraConfig() throws Exception {
    String alonzoJson = getFixture("alonzo-genesis.json");
    List<?> values = v8V1Values();
    List<String> names =
        com.zw3rk.bean.plutus.uplc.CostModelParamOrder.names(
            com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage.PLUTUS_V1);
    // The fixture is the deployed 332-name v8 vector; the enum has grown past it (plutus 1.73
    // appends names), so name only the prefix the fixture has values for.
    names = names.subList(0, values.size());
    assertEquals(values.size(), names.size());
    StringBuilder obj = new StringBuilder("{");
    for (int i = 0; i < names.size(); i++) {
      if (i > 0) {
        obj.append(", ");
      }
      obj.append('"').append(names.get(i)).append("\": ").append(values.get(i));
    }
    obj.append('}');
    int costModelsAt = alonzoJson.indexOf("\"costModels\"");
    int v1At = alonzoJson.indexOf("\"PlutusV1\"", costModelsAt);
    int arrStart = alonzoJson.indexOf('[', v1At);
    int arrEnd = alonzoJson.indexOf(']', arrStart);
    String swapped = alonzoJson.substring(0, arrStart) + obj + alonzoJson.substring(arrEnd + 1);
    int at = swapped.indexOf("\"extraConfig\"");
    int open = swapped.indexOf('{', at);
    int depth = 0;
    int end = open;
    for (; end < swapped.length(); end++) {
      char c = swapped.charAt(end);
      depth += c == '{' ? 1 : c == '}' ? -1 : 0;
      if (depth == 0) {
        break;
      }
    }
    String stripped =
        swapped.substring(0, at) + swapped.substring(end + 1).replaceFirst("^\\s*,", "");
    return stripped.replaceAll(",\\s*}\\s*$", "}");
  }

  /** The fixture's {@code extraConfig.costModels.PlutusV1} flat values (the v8-length vector). */
  private static List<?> v8V1Values() throws Exception {
    Map<?, ?> alonzo =
        (Map<?, ?>)
            com.zw3rk.bean.diagnostics.json.DiagnosticsJson.parse(getFixture("alonzo-genesis.json"));
    Map<?, ?> models = (Map<?, ?>) ((Map<?, ?>) alonzo.get("extraConfig")).get("costModels");
    return (List<?>) models.get("PlutusV1");
  }
}
