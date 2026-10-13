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

import static com.zw3rk.bean.node.RcaRatifyFixtures.ADA;
import static com.zw3rk.bean.node.RcaRatifyFixtures.CC_HOT;
import static com.zw3rk.bean.node.RcaRatifyFixtures.DEPOSIT;
import static com.zw3rk.bean.node.RcaRatifyFixtures.DREP_A;
import static com.zw3rk.bean.node.RcaRatifyFixtures.RETURN_CRED;
import static com.zw3rk.bean.node.RcaRatifyFixtures.ROLE_COMMITTEE_HOT_KEY;
import static com.zw3rk.bean.node.RcaRatifyFixtures.ROLE_DREP_KEY;
import static com.zw3rk.bean.node.RcaRatifyFixtures.WITHDRAWAL;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerState;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Reward-drift root cause (2026-10-13), the consequence that reached the rewards: the deposit of an
 * action the chain enacts at a boundary is stake in the snapshot of the NEXT boundary.
 *
 * <p>Upstream's Conway EPOCH rule takes the stake snapshot first and returns the deposits of the
 * enacted, expired and removed-due-to-enactment actions afterwards, together, at the same boundary
 * (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:289-290} SNAP, {@code :331-333} {@code
 * returnProposalDeposits allRemovedGovActions}). So a deposit returned at the boundary into E is
 * NOT in the snapshot frozen at that boundary, and IS in the snapshot frozen at the boundary into E
 * + 1. That snapshot is the {@code go} snapshot of the reward payout three boundaries later, and
 * its total active stake scales every pool's reward ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs}).
 *
 * <p>Bean returns an enacted deposit at the same place ({@code LedgerStateTracker.advanceEpochTo},
 * after the tick) and an expired one at the same place ({@code LedgerState.tickEpochW35}, after the
 * freeze). The position is right. What was wrong on mainnet is that bean did not enact: the action
 * then leaves through the expiry pass one or more boundaries later, and the snapshots in between
 * lack the deposit. This test states the result at the stake level; it is red for the reason {@link
 * Regression_rca_ratify_expired_drep_is_outside_the_drep_ratio} is red.
 *
 * <p>The chain is that test's, one epoch longer: PW enacts entering epoch 5.
 */
final class Regression_rca_ratify_enacted_deposit_is_in_the_next_stake_snapshot {

  private static final byte[] INFO = RcaRatifyFixtures.infoTx();
  private static final byte[] WITHDRAW = RcaRatifyFixtures.treasuryWithdrawalTx();
  private static final Governance.GovActionId PW = RcaRatifyFixtures.id(WITHDRAW, 0);

  private static long markStake(LedgerState sigma) {
    return sigma.stakeSnapshots().orElseThrow().mark().stake().getOrDefault(RETURN_CRED, 0L);
  }

  private static void check(Path dir, long stakeOfB) {
    Ws56GenesisChainFixtures.Node node =
        RcaRatifyFixtures.boot(
            dir,
            RcaRatifyFixtures.sigmaWithDRepStake(60 * ADA, stakeOfB),
            RcaRatifyFixtures.conwayGenesis(),
            RcaRatifyFixtures.shelleyGenesis(10));
    RcaRatifyFixtures.Chain chain =
        new RcaRatifyFixtures.Chain(node.sink())
            .block(0, RcaRatifyFixtures.committeeAndTwoDRepsTx(), INFO)
            .block(1)
            .block(2)
            .block(
                3,
                WITHDRAW,
                RcaRatifyFixtures.yesVoteTx(ROLE_COMMITTEE_HOT_KEY, CC_HOT, PW),
                RcaRatifyFixtures.yesVoteTx(ROLE_DREP_KEY, DREP_A, PW))
            .block(4)
            .block(5);
    LedgerState sigma = node.sigma().ledgerState();
    assertEquals(
        0L,
        markStake(sigma),
        "the snapshot of the enactment boundary is taken before the deposit returns"
            + " (Epoch.hs:289 before :331)");
    chain.block(6);
    assertEquals(
        DEPOSIT + WITHDRAWAL,
        markStake(sigma),
        "PW enacted entering epoch 5, so the snapshot frozen entering epoch 6 holds its deposit"
            + " and its withdrawal on the return account. A snapshot without them is short by"
            + " that stake, and so is the total active stake the rewards are divided by");
  }

  @Test
  void theDepositOfAnActionEnactedAtABoundaryIsStakeInTheNextSnapshot(@TempDir Path dir) {
    check(dir, 40 * ADA);
  }

  /** The control: without the expired DRep's stake bean enacts, and the snapshots are right. */
  @Test
  void controlWhenBeanEnactsTheSnapshotsAreRight(@TempDir Path dir) {
    check(dir, 0L);
  }
}
