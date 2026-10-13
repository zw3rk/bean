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
import static com.zw3rk.bean.node.RcaRatifyFixtures.DEPOSIT;
import static com.zw3rk.bean.node.RcaRatifyFixtures.POOL_X;
import static com.zw3rk.bean.node.RcaRatifyFixtures.POOL_Y;
import static com.zw3rk.bean.node.RcaRatifyFixtures.RETURN_CRED;
import static com.zw3rk.bean.node.RcaRatifyFixtures.REWARD_Y;
import static com.zw3rk.bean.node.RcaRatifyFixtures.ROLE_POOL;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Governance;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Reward-drift root cause (2026-10-13), defect 3: a pool that did not vote is counted by what its
 * reward account's DRep delegation says, from protocol version 10 on.
 *
 * <p>Upstream (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:209-222}): a pool without a vote is No
 * on a HardForkInitiation; in the bootstrap phase (protocol version 9, {@code Era.hs:257-258}) it
 * abstains; otherwise {@code defaultStakePoolVote} decides ({@code Governance.hs:560-577}): the
 * reward account delegated to always-abstain leaves the pool's stake out of the denominator,
 * delegated to always-no-confidence makes it a Yes on a NoConfidence motion, anything else is No.
 *
 * <p>Bean's recurring tally calls the overload that gives every silent pool No ({@code
 * RatifyMonitor.java:1277-1288}, {@code LiveRatifyInputs.java:76-93}). The mainnet instance is the
 * NewCommittee the network enacted entering epoch 654 and bean did not.
 *
 * <p>Pool X holds 30 ADA, pool Y 70 ADA; a committee action needs 51 % of the pool stake and no
 * DRep vote. The action and the votes are in epoch 0, the pulser is frozen entering 1 and applied
 * entering 2. An enacted action returns its deposit.
 */
final class Regression_rca_ratify_silent_pool_votes_by_its_reward_account {

  private static final byte[] UPDATE = RcaRatifyFixtures.updateCommitteeTx();
  private static final Governance.GovActionId UC = RcaRatifyFixtures.id(UPDATE, 0);
  private static final byte[] MOTION = RcaRatifyFixtures.noConfidenceTx();

  private static final int ALWAYS_ABSTAIN = 2;
  private static final int ALWAYS_NO_CONFIDENCE = 3;

  /** Fold epochs 0 to 2 with {@code epochZero} in the first block; the return account's balance. */
  private static long depositReturnedEnteringTwo(Path dir, int major, List<byte[]> epochZero) {
    Ws56GenesisChainFixtures.Node node =
        RcaRatifyFixtures.boot(
            dir,
            RcaRatifyFixtures.sigmaWithPools(30 * ADA, 70 * ADA),
            RcaRatifyFixtures.conwayGenesis(),
            RcaRatifyFixtures.shelleyGenesis(major));
    new RcaRatifyFixtures.Chain(node.sink())
        .block(0, epochZero.toArray(byte[][]::new))
        .block(1)
        .block(2);
    return node.sigma().ledgerState().rewardBalanceOf(RETURN_CRED);
  }

  private static List<byte[]> txs(byte[]... bodies) {
    return new ArrayList<>(List.of(bodies));
  }

  @Test
  void aSilentPoolWhoseRewardAccountAlwaysAbstainsLeavesTheDenominator(@TempDir Path dir) {
    long balance =
        depositReturnedEnteringTwo(
            dir,
            10,
            txs(
                RcaRatifyFixtures.voteDelegationToPseudoDRepTx(REWARD_Y, ALWAYS_ABSTAIN),
                UPDATE,
                RcaRatifyFixtures.yesVoteTx(ROLE_POOL, POOL_X, UC)));
    assertEquals(
        DEPOSIT,
        balance,
        "Y did not vote and its reward account delegates to always-abstain: its 70 ADA leave the"
            + " denominator (Ratify.hs:220). X's Yes is 30 of 30, above 51 %, so the committee"
            + " action enacts entering epoch 2 and its deposit returns. Counted as No, Y makes the"
            + " ratio 30 %");
  }

  @Test
  void aSilentPoolWhoseRewardAccountHasNoConfidenceBacksANoConfidenceMotion(@TempDir Path dir) {
    long balance =
        depositReturnedEnteringTwo(
            dir,
            10,
            txs(
                RcaRatifyFixtures.voteDelegationToPseudoDRepTx(REWARD_Y, ALWAYS_NO_CONFIDENCE),
                MOTION));
    assertEquals(
        DEPOSIT,
        balance,
        "nobody voted. Y's reward account delegates to always-no-confidence, so its 70 ADA are a"
            + " Yes on the motion (Ratify.hs:218-219); X is No. 70 of 100 is above 51 %, the"
            + " motion enacts entering epoch 2 and its deposit returns");
  }

  @Test
  void aSilentPoolWithAnyOtherRewardAccountIsNo(@TempDir Path dir) {
    long balance =
        depositReturnedEnteringTwo(
            dir, 10, txs(UPDATE, RcaRatifyFixtures.yesVoteTx(ROLE_POOL, POOL_X, UC)));
    assertEquals(
        0L,
        balance,
        "Y's reward account has no DRep delegation: Y is No (Ratify.hs:221), the ratio is 30 %,"
            + " nothing enacts");
  }

  @Test
  void inTheBootstrapPhaseASilentPoolAbstainsWhateverItsRewardAccountSays(@TempDir Path dir) {
    long balance =
        depositReturnedEnteringTwo(
            dir, 9, txs(UPDATE, RcaRatifyFixtures.yesVoteTx(ROLE_POOL, POOL_X, UC)));
    assertEquals(
        DEPOSIT,
        balance,
        "protocol version 9: a pool without a vote abstains (Ratify.hs:216), so X's Yes is 30 of"
            + " 30 and the action enacts. The reward-account rule starts at version 10");
  }

  /** The control: both pools vote Yes, so the fixture's pool stake and pool votes do count. */
  @Test
  void controlWhenEveryPoolVotesYesTheActionEnacts(@TempDir Path dir) {
    long balance =
        depositReturnedEnteringTwo(
            dir,
            10,
            txs(
                UPDATE,
                RcaRatifyFixtures.yesVoteTx(ROLE_POOL, POOL_X, UC),
                RcaRatifyFixtures.yesVoteTx(ROLE_POOL, POOL_Y, UC)));
    assertEquals(DEPOSIT, balance, "100 of 100 ADA vote Yes: the action enacts entering epoch 2");
  }
}
