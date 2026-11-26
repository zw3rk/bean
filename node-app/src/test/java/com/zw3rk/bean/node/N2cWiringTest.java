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
}
