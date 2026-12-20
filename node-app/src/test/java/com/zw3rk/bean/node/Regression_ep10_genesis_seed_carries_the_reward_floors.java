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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.GenesisPParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.node.genesis.GenesisParamInputs;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * EP10: a chain born at protocol major 12 (the W51 Leios testnet: shelley {@code minPoolCost} 170
 * ADA, dijkstra {@code minPoolMargin} 0.015) seeds the reward floors its reward updates are paid
 * under. The from-genesis seed took rho/tau/a0/nOpt/d from the shelley genesis alone, so every
 * reward update paid pools on their registered margin, as below major 12; see {@code
 * Regression_ep10_major12_reward_floors_on_cost_and_margin} for what that moved.
 */
final class Regression_ep10_genesis_seed_carries_the_reward_floors {

  private static final Ratio MARGIN = Ratio.of(3, 200);
  private static final long COST = 170_000_000L;

  private static byte[] resource(String name) throws Exception {
    try (InputStream in =
        Regression_ep10_genesis_seed_carries_the_reward_floors.class.getResourceAsStream(name)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + name);
      }
      return in.readAllBytes();
    }
  }

  private static String live(String name) throws Exception {
    return new String(resource("/genesis/live-d68984be/" + name), StandardCharsets.UTF_8);
  }

  /** (+) B1's genesis base for the live Leios genesis set gives the seed both floors. */
  @Test
  void theDijkstraBornGenesisSeedsBothFloors() throws Exception {
    ShelleyGenesis shelley = ShelleyGenesis.parse(live("shelley-genesis.json"));
    GenesisParamState b1 =
        new GenesisParamState(
            GenesisPParams.build(
                GenesisParamInputs.parse(
                    shelley,
                    live("alonzo-genesis.json"),
                    live("conway-genesis.json"),
                    live("dijkstra-genesis.json"))));
    RewardParams seed =
        FullNodeMain.withGenesisRewardFloors(
            shelley.rewardParams(), Optional.of(GenesisPParams.toArray(b1.baseEntries())));
    assertTrue(seed.hasRewardFloors(), "a major-12 birth is paid under the floors");
    assertEquals(COST, seed.minPoolCost());
    assertEquals(0, MARGIN.compareTo(seed.minPoolMargin()));
    RewardParams plain = shelley.rewardParams();
    assertEquals(plain.rho(), seed.rho());
    assertEquals(plain.tau(), seed.tau());
    assertEquals(plain.a0(), seed.a0());
    assertEquals(plain.nOpt(), seed.nOpt());
    assertEquals(plain.d(), seed.d());
    assertEquals(plain.maxPledgeLeverage(), seed.maxPledgeLeverage());
  }

  /** (+) The Haskell node's own served parameters (vendored, epoch 33) read to the same floors. */
  @Test
  void theHaskellNodesParametersCarryTheSameFloors() throws Exception {
    RewardParams rp =
        SnapshotLoader.rewardParamsFromArray(
            resource("/genesis/live-d68984be/haskell-pparams-epoch33.cbor"));
    assertTrue(rp.hasRewardFloors());
    assertEquals(COST, rp.minPoolCost());
    assertEquals(0, MARGIN.compareTo(rp.minPoolMargin()));
  }

  /** (-) Without B1 (a snapshot boot, an unbuilt state) the seed is the shelley one, unchanged. */
  @Test
  void withoutTheGenesisArrayTheSeedIsUnchanged() throws Exception {
    RewardParams plain = ShelleyGenesis.parse(live("shelley-genesis.json")).rewardParams();
    assertSame(plain, FullNodeMain.withGenesisRewardFloors(plain, Optional.empty()));
  }
}
