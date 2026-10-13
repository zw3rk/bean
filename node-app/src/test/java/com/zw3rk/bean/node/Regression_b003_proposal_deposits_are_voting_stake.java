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
import static com.zw3rk.bean.node.RcaRatifyFixtures.POOL_X;
import static com.zw3rk.bean.node.RcaRatifyFixtures.POOL_Y;
import static com.zw3rk.bean.node.RcaRatifyFixtures.RETURN_CRED;
import static com.zw3rk.bean.node.RcaRatifyFixtures.RETURN_POOL;
import static com.zw3rk.bean.node.RcaRatifyFixtures.RETURN_STAKE;
import static com.zw3rk.bean.node.RcaRatifyFixtures.REWARD_X;
import static com.zw3rk.bean.node.RcaRatifyFixtures.REWARD_Y;
import static com.zw3rk.bean.node.RcaRatifyFixtures.ROLE_COMMITTEE_HOT_KEY;
import static com.zw3rk.bean.node.RcaRatifyFixtures.ROLE_DREP_KEY;
import static com.zw3rk.bean.node.RcaRatifyFixtures.ROLE_POOL;
import static com.zw3rk.bean.node.RcaRatifyFixtures.STAKER_X;
import static com.zw3rk.bean.node.RcaRatifyFixtures.STAKER_Y;
import static com.zw3rk.bean.node.RcaRatifyFixtures.TREASURY;
import static com.zw3rk.bean.node.RcaRatifyFixtures.WITHDRAWAL;
import static com.zw3rk.bean.node.Ws39SettledFixtures.credential;
import static com.zw3rk.bean.node.Ws39SettledFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Defects E11 and T17: the deposit of a tabled proposal is voting stake of its return account, in
 * the DRep distribution and in the pool distribution.
 *
 * <p>Upstream (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Governance/DRepPulser.hs:209-241}, {@code
 * computeDRepDistr}): for every account, {@code stakeAndDeposits} is its instant stake plus its
 * proposal deposits ({@code :216}); the account's DRep gets that plus the reward balance ({@code
 * :228-232}); the account's pool, when it is in the distribution, gets the deposit, and so does the
 * distribution's total ({@code :220-227}). The deposits are those of the proposals the boundary
 * kept, per return credential ({@code Governance.hs:511}, {@code Governance/Proposals.hs:566-577}).
 *
 * <p>Bean weighted a DRep by UTxO stake plus rewards and a pool by its stake in the mark. A deposit
 * is neither (it left the UTxO and is not a reward), so a proposer's locked coin stopped voting.
 * The deposit here is 100,000 ADA against 100 ADA of other stake, so it alone decides each tally.
 * Both chains go through the production follow composite, as the other tests of this analysis do.
 */
final class Regression_b003_proposal_deposits_are_voting_stake {

  private static final byte[] INFO = RcaRatifyFixtures.infoTx();
  private static final byte[] WITHDRAW = RcaRatifyFixtures.treasuryWithdrawalTx();
  private static final Governance.GovActionId PW = RcaRatifyFixtures.id(WITHDRAW, 0);
  private static final byte[] UPDATE = RcaRatifyFixtures.updateCommitteeTx();
  private static final Governance.GovActionId UC = RcaRatifyFixtures.id(UPDATE, 0);

  // ---- T17: the DRep distribution --------------------------------------------------------------

  /** {@code vote_deleg} of the proposals' return account to DRep A. */
  private static byte[] returnAccountDelegatesToDRepA() {
    CborWriter w = Ws58ChainFixtures.txBody(1).writeUInt(4).writeArrayHeader(1);
    w.writeArrayHeader(3).writeUInt(9);
    credential(w, RETURN_STAKE);
    return credential(w, DREP_A).toByteArray();
  }

  /**
   * DRep A has 60 ADA delegated, DRep B 40 ADA; a treasury withdrawal needs 67 %. Both register in
   * epoch 0 (expiry 2), where an InfoAction is tabled. In epoch 1 the withdrawal PW is tabled and
   * the committee and A vote Yes; B never votes. The pulser frozen entering 2 has {@code
   * reCurrentEpoch = 2}: B is not expired and counts as No. It is applied entering 3.
   *
   * @return the return account's balance after the first block of epoch 3
   */
  private static long foldToEpochThree(Path dir, boolean returnAccountHasADRep) {
    Ws56GenesisChainFixtures.Node node =
        RcaRatifyFixtures.boot(
            dir,
            RcaRatifyFixtures.sigmaWithDRepStake(60 * ADA, 40 * ADA),
            RcaRatifyFixtures.conwayGenesis(),
            RcaRatifyFixtures.shelleyGenesis(10));
    RcaRatifyFixtures.Chain chain = new RcaRatifyFixtures.Chain(node.sink());
    if (returnAccountHasADRep) {
      chain.block(
          0, RcaRatifyFixtures.committeeAndTwoDRepsTx(), returnAccountDelegatesToDRepA(), INFO);
    } else {
      chain.block(0, RcaRatifyFixtures.committeeAndTwoDRepsTx(), INFO);
    }
    chain
        .block(
            1,
            WITHDRAW,
            RcaRatifyFixtures.yesVoteTx(ROLE_COMMITTEE_HOT_KEY, CC_HOT, PW),
            RcaRatifyFixtures.yesVoteTx(ROLE_DREP_KEY, DREP_A, PW))
        .block(2)
        .block(3);
    return node.sigma().ledgerState().rewardBalanceOf(RETURN_CRED);
  }

  @Test
  void aProposersDepositVotesWithItsDRep(@TempDir Path dir) {
    assertEquals(
        DEPOSIT + WITHDRAWAL,
        foldToEpochThree(dir, true),
        "the return account delegates its vote to A and holds the deposits of both tabled"
            + " proposals, 200,000 ADA: they are A's stake (DRepPulser.hs:216, :231). A's Yes is"
            + " 200,060 of 200,100 ADA, above 67 %, so PW enacts entering epoch 3 and its deposit"
            + " and its withdrawal reach the return account. Without the deposits A is 60 of 100");
  }

  /** The valid neighbour: a return account with no DRep backs nobody, and 60 of 100 is too few. */
  @Test
  void aDepositOfAnAccountWithoutADRepBacksNoDRep(@TempDir Path dir) {
    assertEquals(
        0L,
        foldToEpochThree(dir, false),
        "the return account has no DRep delegation: its deposits are in no DRep's stake"
            + " (DRepPulser.hs:228-229). A's Yes is 60 of 100 ADA; nothing enacts");
  }

  // ---- E11: the pool distribution --------------------------------------------------------------

  /**
   * One pool votes on one action: 1 is Yes, 0 is No (the {@code vote} group of the Conway CDDL).
   */
  private static byte[] poolVoteTx(byte[] pool, Governance.GovActionId action, int vote) {
    CborWriter w = Ws58ChainFixtures.txBody(1).writeUInt(19).writeMapHeader(1);
    w.writeArrayHeader(2).writeUInt(ROLE_POOL).writeBytes(pool);
    w.writeMapHeader(1)
        .writeArrayHeader(2)
        .writeBytes(action.txId())
        .writeUInt(action.index())
        .writeArrayHeader(2)
        .writeUInt(vote)
        .writeNull();
    return w.toByteArray();
  }

  /**
   * σ in epoch 0 as {@link RcaRatifyFixtures#sigmaWithPools}: pool X holds 30 ADA, pool Y 70 ADA.
   * The proposals' return account delegates its stake to {@code returnAccountPool}.
   */
  private static LedgerStateTracker sigmaWithPools(byte[] returnAccountPool) {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    ls.seedPots(new Pots(TREASURY, 0L, 0L));
    ls.seedGovActionLifetime(RcaRatifyFixtures.LIFETIME);
    Map<Credential, byte[]> delegations = new HashMap<>();
    delegations.put(RETURN_CRED, returnAccountPool);
    delegations.put(Credential.keyHash(STAKER_X), POOL_X);
    delegations.put(Credential.keyHash(STAKER_Y), POOL_Y);
    ls.seedDelegations(delegations);
    ls.seedRegisteredStake(List.of(Credential.keyHash(REWARD_X), Credential.keyHash(REWARD_Y)));
    ls.seedRewards(
        Map.of(Credential.keyHash(STAKER_X), 30 * ADA, Credential.keyHash(STAKER_Y), 70 * ADA));
    HexFormat hex = HexFormat.of();
    Map<String, byte[]> vrfs = new HashMap<>();
    vrfs.put(hex.formatHex(POOL_X), filled(32, 0x5F));
    vrfs.put(hex.formatHex(POOL_Y), filled(32, 0x6F));
    ls.seedPoolVrfKeys(vrfs);
    Map<String, PoolParameters> params = new HashMap<>();
    params.put(
        hex.formatHex(POOL_X),
        new PoolParameters(0L, 0L, Ratio.ZERO, Credential.keyHash(REWARD_X), List.of()));
    params.put(
        hex.formatHex(POOL_Y),
        new PoolParameters(0L, 0L, Ratio.ZERO, Credential.keyHash(REWARD_Y), List.of()));
    ls.seedPoolParams(params);
    ls.seedCurrentPoolParams(params);
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  /**
   * A committee action needs 51 % of the pool stake. It is tabled in epoch 0, where X votes Yes and
   * Y votes No (an explicit No, so no default vote is involved). The pulser is frozen entering 1
   * and applied entering 2.
   *
   * @return the return account's balance after the first block of epoch 2
   */
  private static long foldToEpochTwo(Path dir, byte[] returnAccountPool) {
    Ws56GenesisChainFixtures.Node node =
        RcaRatifyFixtures.boot(
            dir,
            sigmaWithPools(returnAccountPool),
            RcaRatifyFixtures.conwayGenesis(),
            RcaRatifyFixtures.shelleyGenesis(10));
    new RcaRatifyFixtures.Chain(node.sink())
        .block(0, UPDATE, poolVoteTx(POOL_X, UC, 1), poolVoteTx(POOL_Y, UC, 0))
        .block(1)
        .block(2);
    return node.sigma().ledgerState().rewardBalanceOf(RETURN_CRED);
  }

  @Test
  void aProposersDepositIsStakeOfThePoolItDelegatesTo(@TempDir Path dir) {
    assertEquals(
        DEPOSIT,
        foldToEpochTwo(dir, POOL_X),
        "the return account delegates to X, so the 100,000 ADA deposit is X's voting stake and"
            + " the total's (DRepPulser.hs:226-227). X's Yes is 100,030 of 100,100 ADA, above"
            + " 51 %: the action enacts entering epoch 2 and its deposit returns. Without the"
            + " deposit X is 30 of 100");
  }

  /** The valid neighbour: a pool outside the distribution takes no deposit, and 30 % is too few. */
  @Test
  void aDepositOfAnAccountWhosePoolIsNotInTheDistributionChangesNoStake(@TempDir Path dir) {
    assertEquals(
        0L,
        foldToEpochTwo(dir, RETURN_POOL),
        "the return account's pool is not in the mark's distribution: the lookup fails"
            + " (DRepPulser.hs:223) and no stake moves. X's Yes is 30 of 100 ADA; nothing enacts");
  }
}
