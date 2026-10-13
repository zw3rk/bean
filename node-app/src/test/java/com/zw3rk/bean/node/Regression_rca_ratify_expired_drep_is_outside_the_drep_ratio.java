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
 * Reward-drift root cause (2026-10-13), defect 1: the recurring RATIFY tally keeps an EXPIRED
 * DRep's stake in the denominator of the DRep ratio.
 *
 * <p>Upstream leaves an expired DRep out of both sides (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:267}: {@code reCurrentEpoch >
 * drepExpiry drepState -> (yes, tot)}). {@code reDRepState} and {@code reCurrentEpoch} are the
 * pulser's, frozen at the boundary the pulser was created at ({@code Governance.hs:504-505}, {@code
 * Governance/DRepPulser.hs:403-404}). A DRep's expiry is {@code epoch + dRepActivity} at its
 * registration and at each vote ({@code Rules/GovCert.hs:286-306}, {@code Rules/Certs.hs:287-300}).
 *
 * <p>Bean passes {@code cred -> false} as "is expired" ({@code GovernanceBoot.java:1499}), so the
 * stake of a DRep that stopped voting stays in the total and lowers the ratio. On mainnet this made
 * bean enact 2 of the 6 actions the network enacted entering epoch 645; three deposits came back
 * one boundary late and every pool's reward entering 649 was 1.4e-5 too small.
 *
 * <p>The chain ({@code dRepActivity = 2}, treasury withdrawal threshold 67 %):
 *
 * <ul>
 *   <li>epoch 0: the committee hot key; DRep A (60 ADA delegated) and DRep B (40 ADA delegated)
 *       register, expiry 2 for both; an InfoAction is tabled, so no later epoch is dormant;
 *   <li>epoch 3: a TreasuryWithdrawals PW is tabled; the committee and A vote Yes (A's expiry
 *       becomes 5); B never votes;
 *   <li>the boundary into 4 freezes the pulser: {@code reCurrentEpoch = 4}, A expires after 5, B
 *       expired after 2;
 *   <li>the boundary into 5 applies it: B is out of the ratio, A's Yes is 60 of 60, PW enacts.
 * </ul>
 */
final class Regression_rca_ratify_expired_drep_is_outside_the_drep_ratio {

  private static final byte[] INFO = RcaRatifyFixtures.infoTx();
  private static final byte[] WITHDRAW = RcaRatifyFixtures.treasuryWithdrawalTx();
  private static final Governance.GovActionId PW = RcaRatifyFixtures.id(WITHDRAW, 0);

  /** The chain up to and including the first block of epoch 5; returns σ. */
  static LedgerState foldToEpochFive(Path dir, long stakeOfB) {
    Ws56GenesisChainFixtures.Node node =
        RcaRatifyFixtures.boot(
            dir,
            RcaRatifyFixtures.sigmaWithDRepStake(60 * ADA, stakeOfB),
            RcaRatifyFixtures.conwayGenesis(),
            RcaRatifyFixtures.shelleyGenesis(10));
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
    return node.sigma().ledgerState();
  }

  @Test
  void theStakeOfAnExpiredDRepIsInNeitherSideOfTheRatio(@TempDir Path dir) {
    LedgerState sigma = foldToEpochFive(dir, 40 * ADA);
    assertEquals(
        DEPOSIT + WITHDRAWAL,
        sigma.rewardBalanceOf(RETURN_CRED),
        "B expired after epoch 2 and reCurrentEpoch is 4: its 40 ADA are not in the total"
            + " (Ratify.hs:267). A's Yes is 60 of 60, above 67 %, so PW enacts entering epoch 5"
            + " and its deposit and its withdrawal reach the return account. With B's stake in"
            + " the total the ratio is 60 %, and nothing is paid");
  }

  /** The control: the same chain without B's stake enacts today, so the fixture can enact. */
  @Test
  void controlWithoutTheStaleStakeTheSameChainEnacts(@TempDir Path dir) {
    LedgerState sigma = foldToEpochFive(dir, 0L);
    assertEquals(
        DEPOSIT + WITHDRAWAL,
        sigma.rewardBalanceOf(RETURN_CRED),
        "60 of 60 ADA vote Yes: PW enacts entering epoch 5");
  }
}
