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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRetirement;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Defect Q31 (b108): the replay's ledger never learned the {@code poolDeposit} parameter, so a
 * retired pool's deposit was refunded to nobody.
 *
 * <p>Rule: {@code Shelley/Rules/PoolReap.hs:179-193} (cardano-ledger {@code a8202cd7f3}; lines
 * 180-194 at conway-1.22.1.0): at POOLREAP every retiring pool's deposit is refunded to its reward
 * account if that account is registered, and the unclaimed remainder goes to the treasury.
 */
final class Regression_b108_q31_retired_pool_deposit_is_refunded {

  private static final String ALONZO_GENESIS =
      "{ \"maxValueSize\": 5000, \"collateralPercentage\": 150, \"maxCollateralInputs\": 3 }";
  private static final String CONWAY_GENESIS =
      "{ \"committeeMinSize\": 7, \"committeeMaxTermLength\": 146, \"govActionLifetime\": 6,"
          + " \"govActionDeposit\": 100000000000, \"dRepDeposit\": 500000000, \"dRepActivity\": 20,"
          + " \"plutusV3CostModel\": [1, 2, 3] }";
  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");
  private static final long PREVIEW_POOL_DEPOSIT = 500_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final Credential OPERATOR_ACCOUNT = Credential.keyHash(filled(28, 0x99));
  private static final byte[] POOL = filled(28, 0x4A);

  private static GenesisStakingReplay replay(LedgerState ls) throws IOException {
    GenesisStakingReplay replay = new GenesisStakingReplay(ls, new GovernanceTracker(), PREVIEW);
    replay.seedGenesis();
    ls.seedPots(new Pots(0L, 1_000_000_000_000L, 0L));
    replay.enableSelfContainedRatify(
        ShelleyGenesis.parse(resource("/genesis/preview-shelley-genesis.json")),
        ALONZO_GENESIS,
        CONWAY_GENESIS,
        /* bootstrapEpoch */ 50L,
        /* conwayProtocolMajor */ 9L);
    ls.seedRegisteredStake(List.of(OPERATOR_ACCOUNT));
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new PoolRegistration(
                    POOL,
                    filled(32, 1),
                    new PoolParameters(
                        1_000L,
                        340L,
                        Ratio.of(1, 50),
                        OPERATOR_ACCOUNT,
                        List.of(OPERATOR_ACCOUNT)))),
            List.of()));
    return replay;
  }

  @Test
  void aRetiredPoolsDepositIsRefundedToItsRegisteredRewardAccount() throws IOException {
    LedgerState ls = new LedgerState();
    GenesisStakingReplay replay = replay(ls);
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(), List.of(), List.of(), List.of(new PoolRetirement(POOL, 1L))));

    replay.advanceEpochTo(PREVIEW.firstSlotOf(1L));

    assertEquals(PREVIEW_POOL_DEPOSIT, ls.rewardBalanceOf(OPERATOR_ACCOUNT));
  }

  @Test
  void aPoolThatIsNotRetiredRefundsNothing() throws IOException {
    LedgerState ls = new LedgerState();
    GenesisStakingReplay replay = replay(ls);

    replay.advanceEpochTo(PREVIEW.firstSlotOf(2L));

    assertEquals(0L, ls.rewardBalanceOf(OPERATOR_ACCOUNT));
  }

  private static String resource(String path) throws IOException {
    try (InputStream in =
        Regression_b108_q31_retired_pool_deposit_is_refunded.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + path);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
