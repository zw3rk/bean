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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.GenesisPParams;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.genesis.GenesisParamInputs;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.CollateralFeeStore;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * B1 on the stored-chain re-fold: {@link LedgerStage#rebuildFromGenesis} over the WS56 chain (a
 * real {@code ChainDb}; P5, a HardForkInitiation to 10, enacts entering epoch 2; P1, a
 * ParameterChange of key 30, enacts entering epoch 3) with B1's state riding on the enacted-updates
 * sink and the {@code onArmed} version tap, as {@code LedgerStage.build} wires them. Then a
 * rollback across both boundaries.
 */
final class Regression_b1_refold_of_a_stored_chain {

  @TempDir Path dir;

  @AfterEach
  void clean() {
    System.clearProperty(com.zw3rk.bean.ledger.conway.Enact.RATIFY_ENACT_PROPERTY);
    GenesisParamShadow.resetForTesting();
  }

  private static String live(String name) throws Exception {
    try (InputStream in =
        Regression_b1_refold_of_a_stored_chain.class.getResourceAsStream(
            "/genesis/live-d68984be/" + name)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static byte[] pair(long major) {
    return new CborWriter().writeArrayHeader(2).writeUInt(major).writeUInt(0).toByteArray();
  }

  private static byte[] version(GenesisParamState s, long epoch) {
    return GenesisPParams.slots(s.servedArrayFor(epoch)).get(12);
  }

  @Test
  void theRefoldKeysTheVersionAndTheStaleKeyAtTheEnteringEpochAndARollbackUndoesBoth()
      throws Exception {
    // The stale-key assertions pin the ratify.enact=OFF (WS76 F2) posture: with the flag on
    // (the default) key 30 is served as enacted and nothing is stale.
    System.setProperty(
        com.zw3rk.bean.ledger.conway.Enact.RATIFY_ENACT_PROPERTY, "false");
    ShelleyGenesis shelley = ShelleyGenesis.parse(live("shelley-genesis.json"));
    GenesisParamState state =
        new GenesisParamState(
            GenesisPParams.build(
                GenesisParamInputs.parse(
                    shelley,
                    live("alonzo-genesis.json"),
                    live("conway-genesis.json"),
                    live("dijkstra-genesis.json"))));
    GenesisParamShadow shadow =
        new GenesisParamShadow(
            state,
            null,
            new GenesisParamShadow.Sources(
                null, null, null, null, () -> 12, null, null, 1000, 90_112));
    try (ChainDb full = Ws56GenesisChainFixtures.chain(dir.resolve("full"))) {
      Ws56GenesisChainFixtures.Node node =
          Ws56GenesisChainFixtures.boot(
              full,
              CollateralFeeStore.inMemory(),
              null,
              dir.resolve("scratch"),
              new LedgerPoint(0L, new byte[32]),
              LedgerStage.withShadow(null, shadow),
              LedgerStage.shadowTap(shadow));
      shadow.endRefold();

      assertArrayEquals(pair(9), version(state, 1), "the fixture chain is born at 9 (X18)");
      assertArrayEquals(pair(10), version(state, 2), "P5 enacts entering epoch 2");
      assertTrue(state.staleSince(2).isEmpty());
      assertEquals(java.util.Map.of(30, 3L), state.staleSince(3), "P1 (key 30) enacts entering 3");
      assertEquals(1, state.staleDistinctTotal());
      assertTrue(shadow.prometheus().contains("bean_genesis_params_stale_keys_total 1"));
      // Nothing was compared against a consumer here: those say so instead of "0".
      assertTrue(
          shadow.prometheus().contains("bean_genesis_params_compared{consumer=\"mempool\"} 0"),
          shadow.prometheus());

      node.monitor().setRolledBackToEpochSink(LedgerStage.withShadowRollback(null, shadow));
      // The monitor remembers the boundaries back to epoch 2 (k = 1): roll back into epoch 2.
      node.monitor()
          .rollbackTo(new LedgerPoint(2 * Ws56GenesisChainFixtures.EPOCH + 6, new byte[32]));

      assertArrayEquals(pair(10), version(state, 5), "the fork into epoch 2 stays");
      assertTrue(state.staleSince(9).isEmpty(), "the boundary into epoch 3 is undone: no stale key");
    }
  }
}
