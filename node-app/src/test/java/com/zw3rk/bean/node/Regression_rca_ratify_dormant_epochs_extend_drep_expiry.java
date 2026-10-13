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
 * Reward-drift root cause (2026-10-13), defect 2: a DRep's expiry is extended by the epochs in
 * which there was nothing to vote on, and only by those.
 *
 * <p>Upstream (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway}):
 *
 * <ul>
 *   <li>EPOCH adds one to {@code vsNumDormantEpochs} at every boundary that leaves no proposal with
 *       {@code eNo <= gasExpiresAfter} ({@code Rules/Epoch.hs:199-205}, called at {@code :345});
 *   <li>the first transaction that tables a proposal adds the counter to every DRep's expiry and
 *       resets it ({@code Rules/Certs.hs:266-277}, {@code :317-338});
 *   <li>a registration, an update and a vote set the expiry to {@code epoch + dRepActivity -
 *       numDormantEpochs} ({@code Rules/GovCert.hs:286-306}, {@code :262-270}, {@code
 *       Rules/Certs.hs:287-300});
 *   <li>RATIFY drops a DRep when {@code reCurrentEpoch > drepExpiry} ({@code Rules/Ratify.hs:267}).
 * </ul>
 *
 * <p>The chain ({@code dRepActivity = 2}, treasury withdrawal threshold 67 %):
 *
 * <ul>
 *   <li>epoch 0: the committee hot key; DRep A (60 ADA) and DRep B (40 ADA) register, expiry 2;
 *       nothing is tabled, so the boundaries into 1, 2, 3 and 4 each count a dormant epoch;
 *   <li>epoch 4: a TreasuryWithdrawals PW is tabled: every expiry becomes 2 + 4 = 6 and the counter
 *       is 0 again; the committee and A vote Yes (A's expiry is 4 + 2 = 6); B never votes;
 *   <li>entering 6 (the pulser of 5) and entering 7 (the pulser of 6): B is NOT expired, {@code 5 >
 *       6} and {@code 6 > 6} are false, the ratio is 60 of 100, PW does not enact;
 *   <li>epoch 6: A votes Yes again (expiry 8);
 *   <li>entering 8 (the pulser of 7): B is expired, {@code 7 > 6}; the ratio is 60 of 60; PW
 *       enacts.
 * </ul>
 *
 * <p>Read the result with care. On the code of 2026-10-13 the first two checks pass for the wrong
 * reason (no DRep is ever called expired) and the third fails. A fix that tracks {@code
 * registration + dRepActivity} without the dormant counter calls B expired after epoch 2, enacts PW
 * entering 6, and fails the first check. Only the upstream rule passes all three.
 */
final class Regression_rca_ratify_dormant_epochs_extend_drep_expiry {

  private static final byte[] WITHDRAW = RcaRatifyFixtures.treasuryWithdrawalTx();
  private static final Governance.GovActionId PW = RcaRatifyFixtures.id(WITHDRAW, 0);

  private static Ws56GenesisChainFixtures.Node node(Path dir, long stakeOfB) {
    return RcaRatifyFixtures.boot(
        dir,
        RcaRatifyFixtures.sigmaWithDRepStake(60 * ADA, stakeOfB),
        RcaRatifyFixtures.conwayGenesis(),
        RcaRatifyFixtures.shelleyGenesis(10));
  }

  /** Epochs 0 to 5: four dormant boundaries, then PW and its votes in epoch 4. */
  private static RcaRatifyFixtures.Chain throughEpochFive(Ws56GenesisChainFixtures.Node node) {
    return new RcaRatifyFixtures.Chain(node.sink())
        .block(0, RcaRatifyFixtures.committeeAndTwoDRepsTx())
        .block(1)
        .block(2)
        .block(3)
        .block(
            4,
            WITHDRAW,
            RcaRatifyFixtures.yesVoteTx(ROLE_COMMITTEE_HOT_KEY, CC_HOT, PW),
            RcaRatifyFixtures.yesVoteTx(ROLE_DREP_KEY, DREP_A, PW))
        .block(5);
  }

  @Test
  void aDRepStaysInTheRatioForItsActivityPlusTheDormantEpochs(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = node(dir, 40 * ADA);
    LedgerState sigma = node.sigma().ledgerState();
    RcaRatifyFixtures.Chain chain = throughEpochFive(node);

    chain.block(6, RcaRatifyFixtures.yesVoteTx(ROLE_DREP_KEY, DREP_A, PW));
    assertEquals(
        0L,
        sigma.rewardBalanceOf(RETURN_CRED),
        "entering 6: B registered in epoch 0 with dRepActivity 2, and four dormant epochs moved"
            + " its expiry to 6 (Certs.hs:317-338). reCurrentEpoch 5 is not past it, so its 40"
            + " ADA are in the total, the ratio is 60 %, and PW does not enact");
    chain.block(7);
    assertEquals(
        0L,
        sigma.rewardBalanceOf(RETURN_CRED),
        "entering 7: reCurrentEpoch 6 is not past expiry 6 either");
    chain.block(8);
    assertEquals(
        DEPOSIT + WITHDRAWAL,
        sigma.rewardBalanceOf(RETURN_CRED),
        "entering 8: reCurrentEpoch 7 is past B's expiry 6, so B is out of the ratio"
            + " (Ratify.hs:267). A voted again in epoch 6 and expires after 8. The ratio is 60 of"
            + " 60 and PW enacts");
  }

  /** The control: without B's stake the same chain enacts entering 6, today and upstream. */
  @Test
  void controlWithoutTheSilentStakeTheSameChainEnactsEnteringSix(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = node(dir, 0L);
    throughEpochFive(node).block(6);
    assertEquals(
        DEPOSIT + WITHDRAWAL,
        node.sigma().ledgerState().rewardBalanceOf(RETURN_CRED),
        "60 of 60 ADA vote Yes in the pulser of epoch 5: PW enacts entering 6");
  }
}
