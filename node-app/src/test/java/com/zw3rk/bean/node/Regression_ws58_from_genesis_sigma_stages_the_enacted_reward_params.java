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

import static com.zw3rk.bean.node.Ws58ChainFixtures.ENACTED_RHO;
import static com.zw3rk.bean.node.Ws58ChainFixtures.ENACTING_BLOCK;
import static com.zw3rk.bean.node.Ws58ChainFixtures.GENESIS_REWARD_PARAMS;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.RewardParams;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS58 item 3. On a from-genesis boot nothing handed σ the reward parameters (rho, tau, a0, nOpt)
 * an enacted ParameterChange puts in force: {@code stageEnactedRewardParams} is called only by the
 * one-shot enactor and by the {@code -Dcardano.bean.ratify.enact} sink, and both need a snapshot.
 * So every reward update after such an enactment was computed with the genesis parameters.
 *
 * <p>(+) P1 enacts {@code rho = 1/100} entering epoch 2; σ stages it for epoch 2 and it is the rho
 * in force from the boundary into epoch 3 (L-RWPP: the update computed there rewards epoch 2). (−)
 * The fields P1 does not set keep σ's own values — the Shelley genesis's, not the defaults of the
 * array the from-genesis RATIFY seed ratifies against (its {@code nOpt} is 500, this genesis's
 * 150).
 */
final class Regression_ws58_from_genesis_sigma_stages_the_enacted_reward_params {

  private static final RewardParams ENACTED =
      new RewardParams(
          ENACTED_RHO,
          GENESIS_REWARD_PARAMS.tau(),
          GENESIS_REWARD_PARAMS.a0(),
          GENESIS_REWARD_PARAMS.nOpt());

  @Test
  void theEnactedRhoIsStagedForTheEnteredEpochAndTheRestIsSigmasOwn(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = Ws58ChainFixtures.boot(dir);
    for (int i = 0; i < ENACTING_BLOCK; i++) {
      Ws58ChainFixtures.apply(node.sink(), i);
    }
    LedgerState sigma = node.sigma().ledgerState();
    assertEquals(Map.of(), sigma.snapshot().stagedRewardParams(), "nothing staged before P1");

    Ws58ChainFixtures.apply(node.sink(), ENACTING_BLOCK); // enters epoch 2: P1 enacts
    assertEquals(
        Map.of(2L, ENACTED),
        sigma.snapshot().stagedRewardParams(),
        "P1's rho, over σ's own tau/a0/nOpt, is in force from epoch 2");
    assertEquals(
        GENESIS_REWARD_PARAMS,
        sigma.snapshot().rewardParams().orElseThrow(),
        "the update computed entering epoch 2 still rewards epoch 1 with the genesis rho");

    Ws58ChainFixtures.apply(node.sink(), ENACTING_BLOCK + 1);
    Ws58ChainFixtures.apply(node.sink(), ENACTING_BLOCK + 2); // enters epoch 3
    assertEquals(ENACTED, sigma.snapshot().rewardParams().orElseThrow(), "promoted entering 3");
    assertEquals(Map.of(), sigma.snapshot().stagedRewardParams());
  }

  @Test
  void aRollbackAcrossTheEnactingBoundaryUnstagesIt(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = Ws58ChainFixtures.boot(dir);
    for (int i = 0; i <= ENACTING_BLOCK; i++) {
      Ws58ChainFixtures.apply(node.sink(), i);
    }
    node.sink().rollbackTo(Ws58ChainFixtures.point(ENACTING_BLOCK - 1));
    LedgerState sigma = node.sigma().ledgerState();
    assertEquals(Map.of(), sigma.snapshot().stagedRewardParams(), "unstaged with its boundary");
    assertEquals(GENESIS_REWARD_PARAMS, sigma.snapshot().rewardParams().orElseThrow());
  }
}
