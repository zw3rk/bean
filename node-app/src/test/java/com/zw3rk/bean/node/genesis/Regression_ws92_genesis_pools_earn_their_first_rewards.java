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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.Test;

/**
 * WS92 item B — a genesis stake pool is paid like any other: its parameters are part of the genesis
 * snapshot. Real magic-164 data.
 *
 * <p>The magic-164 shelley-genesis (systemStart 2026-09-07) injects one stake pool under {@code
 * extraConfig.stakePools} — {@code fd32267b…}, cost 0, margin 0, pledge 0, no owners, reward
 * account {@code c002c1f5…} — and one delegator, {@code dda643b0…}, funded with 900 ADA. Upstream
 * registers it in {@code psStakePools} and its genesis snapshots carry it with those parameters
 * (the oracle's epoch-0 {@code pstakeMark/Set/Go.stakePoolsSnapShot}); it forged every block of
 * epochs 0 and 1 (oracle {@code blocksBefore}: 1062, then 1050). The reward update applied entering
 * epoch 2 paid its member {@code dda643b0…} 816,923 lovelace (oracle epoch-2 account), and the
 * reserves fell to 14,991,149,102,674,068 (oracle epoch-2 {@code esChainAccountState}).
 *
 * <p>bean seeded the genesis stake and delegation but not the pool's parameters, and {@code
 * RewardsCalculator} skips a pool without parameters (no leader share, its members {@code
 * continue}). It paid nothing, so 816,923 + 806,977 lovelace (the two genesis-snapshot epochs)
 * stayed in bean's reserves; every later reward update then expanded a slightly larger reserve —
 * the few-lovelace-per-pool, per-epoch excess the oracle diff shows on every rewarded pool once the
 * larger WS92 A/C deltas are gone (WS88's +51,887 → +55,072 on {@code 964a847c…}'s reward
 * credential was mostly A and C; this is its residual).
 */
final class Regression_ws92_genesis_pools_earn_their_first_rewards {

  private static final HexFormat HEX = HexFormat.of();
  private static final String GENESIS = "/genesis/leios-164-shelley-genesis-2026-09-07.json";
  private static final String GENESIS_POOL =
      "fd32267bc1c702ad9b530d4e9f9939ce93bbb99f55f31fbe4989ea88";
  private static final Credential GENESIS_DELEGATOR =
      Credential.keyHash(HEX.parseHex("dda643b05c248cbff2d80fd45dff2b4cb260cd03ea6fa299da3955ef"));

  /** The oracle's epoch-1 and epoch-2 account state ({@code cardano-cli query ledger-state}). */
  private static final long ORACLE_RESERVES_E1 = 14_999_999_100_000_000L;

  private static final long ORACLE_RESERVES_E2 = 14_991_149_102_674_068L;
  private static final long ORACLE_TREASURY_GAIN_E1_TO_E2 = 8_850_500_208_997L - 500_000_000L;
  private static final long ORACLE_FEE_SNAPSHOT_E1 = 3_699_988L;
  private static final long ORACLE_DELEGATOR_REWARD_E2 = 816_923L;

  /** (−→+) the reward update entering epoch 2 pays the genesis pool's member, as upstream does. */
  @Test
  void theFirstRewardUpdatePaysTheGenesisPool() throws IOException {
    String json = genesis();
    ShelleyGenesis genesis = ShelleyGenesis.parse(json);
    LedgerState state = new LedgerState();
    GenesisStakeDistribution.seedInto(
        state, ShelleyGenesisInjection.parse(json)); // as FullNodeMain's genesis bootstrap does
    GenesisStakeDistribution.seedRewards(
        state,
        ShelleyGenesisInjection.parse(json),
        genesis.maxLovelaceSupply(),
        genesis.rewardParams(),
        genesis.poolDeposit());
    state.setDecentralisation(Ratio.ZERO); // the live tracker's sigma-7a retirement
    assertEquals(ORACLE_RESERVES_E1, state.pots().orElseThrow().reserves(), "precondition");

    // Epoch 0: the genesis pool forges 1062 blocks and 3,699,988 lovelace of fees accrue. Cross
    // into epoch 1 (no reward update yet: nothing was frozen before genesis).
    state.seedBlocksThisEpoch(Map.of(GENESIS_POOL, 1062L));
    state.seedLiveFeePot(ORACLE_FEE_SNAPSHOT_E1);
    state.tickEpoch(null);

    // Entering epoch 2: go = the genesis snapshot, nesBprev = epoch 0's blocks, ssFee = epoch 0's.
    RewardsCalculator.Result update =
        state
            .computeRewardUpdate(
                genesis.slotCoeffInverse(), genesis.epochLength(), genesis.maxLovelaceSupply())
            .orElseThrow();

    assertAll(
        () ->
            assertEquals(
                ORACLE_DELEGATOR_REWARD_E2,
                update.rewards().getOrDefault(GENESIS_DELEGATOR, 0L),
                "the genesis pool's member reward (oracle epoch-2 account of dda643b0)"),
        () ->
            assertEquals(
                ORACLE_TREASURY_GAIN_E1_TO_E2, update.deltaTreasury(), "treasury gain (oracle)"),
        () ->
            assertEquals(
                ORACLE_RESERVES_E2,
                ORACLE_RESERVES_E1 - update.deltaReserves(),
                "reserves after the update (oracle epoch 2)"));
  }

  private static String genesis() throws IOException {
    try (InputStream in =
        Regression_ws92_genesis_pools_earn_their_first_rewards.class.getResourceAsStream(GENESIS)) {
      return new String(Objects.requireNonNull(in, GENESIS).readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
