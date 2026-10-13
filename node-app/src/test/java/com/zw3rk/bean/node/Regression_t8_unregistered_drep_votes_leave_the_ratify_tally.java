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
import static com.zw3rk.bean.node.RcaRatifyFixtures.DELEGATOR_B;
import static com.zw3rk.bean.node.RcaRatifyFixtures.DEPOSIT;
import static com.zw3rk.bean.node.RcaRatifyFixtures.DREP_A;
import static com.zw3rk.bean.node.RcaRatifyFixtures.DREP_B;
import static com.zw3rk.bean.node.RcaRatifyFixtures.EPOCH;
import static com.zw3rk.bean.node.RcaRatifyFixtures.RETURN_CRED;
import static com.zw3rk.bean.node.RcaRatifyFixtures.ROLE_COMMITTEE_HOT_KEY;
import static com.zw3rk.bean.node.RcaRatifyFixtures.ROLE_DREP_KEY;
import static com.zw3rk.bean.node.RcaRatifyFixtures.WITHDRAWAL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Defect T8 where it reaches RATIFY: a DRep that unregisters takes its votes with it, and
 * registering again does not bring them back.
 *
 * <p>Upstream (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:610-625}; {@code
 * cardano-ledger-conway-1.22.1.0} {@code Rules/Gov.hs:622-637}, the same text): after GOV has added
 * a transaction's votes, {@code cleanupProposalVotes} removes from {@code gasDRepVotes} of every
 * proposal the credential of each {@code UnRegDRepTxCert} among that transaction's certificates. A
 * registered, unexpired DRep with no vote on an action is in the ratio's total and not in its Yes
 * ({@code Rules/Ratify.hs:269-272} in both).
 *
 * <p>The node's governance fold only added votes, so the tally RATIFY ran on the frozen governance
 * state counted a vote the chain no longer has. Here that vote is 40 of 100 ADA against a 67 %
 * threshold, so it alone decides whether a treasury withdrawal enacts. Every chain goes through the
 * production follow composite, as the other tests of the RATIFY analysis do.
 */
final class Regression_t8_unregistered_drep_votes_leave_the_ratify_tally {

  private static final byte[] INFO = RcaRatifyFixtures.infoTx();
  private static final byte[] WITHDRAW = RcaRatifyFixtures.treasuryWithdrawalTx();
  private static final Governance.GovActionId PW = RcaRatifyFixtures.id(WITHDRAW, 0);
  private static final Governance.Voter B_VOTER =
      new Governance.Voter(Governance.Role.DREP_KEY, DREP_B);

  /** {@code unreg_drep} for DRep B: {@code (17, drep_credential, coin)}. */
  private static byte[] unregisterB() {
    return Ws39SettledFixtures.certsTx(Ws39SettledFixtures.unregDRep(DREP_B));
  }

  /** {@code reg_drep} for B and a {@code vote_deleg} of its delegator: B has its 40 ADA again. */
  private static byte[] registerBAgainWithItsDelegator() {
    CborWriter w = Ws58ChainFixtures.txBody(1).writeUInt(4).writeArrayHeader(2);
    return RcaRatifyFixtures.dRepWithDelegator(w, DREP_B, DELEGATOR_B).toByteArray();
  }

  private static Ws56GenesisChainFixtures.Node boot(Path dir) {
    return RcaRatifyFixtures.boot(
        dir,
        RcaRatifyFixtures.sigmaWithDRepStake(60 * ADA, 40 * ADA),
        RcaRatifyFixtures.conwayGenesis(),
        RcaRatifyFixtures.shelleyGenesis(10));
  }

  /** The block of epoch 1 that tables PW and carries the Yes of the committee, of A and of B. */
  private static byte[][] withdrawalAndThreeYesVotes() {
    return new byte[][] {
      WITHDRAW,
      RcaRatifyFixtures.yesVoteTx(ROLE_COMMITTEE_HOT_KEY, CC_HOT, PW),
      RcaRatifyFixtures.yesVoteTx(ROLE_DREP_KEY, DREP_A, PW),
      RcaRatifyFixtures.yesVoteTx(ROLE_DREP_KEY, DREP_B, PW)
    };
  }

  /**
   * DRep A has 60 ADA delegated, DRep B 40 ADA; a treasury withdrawal needs 67 %. Both register in
   * epoch 0 (expiry 2), where an InfoAction is tabled. In epoch 1 the withdrawal PW is tabled and
   * the committee, A and B vote Yes; the next block of epoch 1 carries {@code afterTheVotes}. The
   * pulser frozen entering 2 has {@code reCurrentEpoch = 2} and is applied entering 3.
   *
   * @return the return account's balance after the first block of epoch 3
   */
  private static long foldToEpochThree(Path dir, byte[]... afterTheVotes) {
    Ws56GenesisChainFixtures.Node node = boot(dir);
    new RcaRatifyFixtures.Chain(node.sink())
        .block(0, RcaRatifyFixtures.committeeAndTwoDRepsTx(), INFO)
        .block(1, withdrawalAndThreeYesVotes())
        .block(1, afterTheVotes)
        .block(2)
        .block(3);
    return node.sigma().ledgerState().rewardBalanceOf(RETURN_CRED);
  }

  @Test
  void aVoteFromBeforeAnUnregistrationDoesNotRatifyOnceTheDRepIsBack(@TempDir Path dir) {
    assertEquals(
        0L,
        foldToEpochThree(dir, unregisterB(), registerBAgainWithItsDelegator()),
        "B's unregistration removed its Yes from PW (Gov.hs:619-625). B registered again in epoch"
            + " 1 (expiry 3) and has its 40 ADA delegated again, so entering 2 it is in the total"
            + " and has not voted (Ratify.hs:269-272): A's Yes is 60 of 100 ADA, below 67 %, and"
            + " nothing enacts. With the removed vote still counted it is 100 of 100");
  }

  /** The valid neighbour: a vote cast after registering again is a vote. */
  @Test
  void aVoteCastAfterRegisteringAgainRatifies(@TempDir Path dir) {
    assertEquals(
        DEPOSIT + WITHDRAWAL,
        foldToEpochThree(
            dir,
            unregisterB(),
            registerBAgainWithItsDelegator(),
            RcaRatifyFixtures.yesVoteTx(ROLE_DREP_KEY, DREP_B, PW)),
        "B voted Yes again after it registered: 100 of 100 ADA, PW enacts entering epoch 3 and its"
            + " deposit and its withdrawal reach the return account");
  }

  /** The valid neighbour: a DRep that never unregisters keeps its vote. */
  @Test
  void aDRepThatStaysRegisteredKeepsItsVote(@TempDir Path dir) {
    assertEquals(
        DEPOSIT + WITHDRAWAL,
        foldToEpochThree(dir),
        "nothing unregisters: A and B are 100 of 100 ADA and PW enacts entering epoch 3");
  }

  /** The valid neighbour: a DRep that unregisters and stays out is not in the ratio at all. */
  @Test
  void aDRepThatUnregistersAndStaysOutIsOutsideTheRatio(@TempDir Path dir) {
    assertEquals(
        DEPOSIT + WITHDRAWAL,
        foldToEpochThree(dir, unregisterB()),
        "B is not registered entering 2, so its delegators' stake is not considered"
            + " (Ratify.hs:265): A's Yes is 60 of 60 ADA and PW enacts");
  }

  // ---- the undo record -------------------------------------------------------------------------

  private static LedgerPoint point(long epoch, long n) {
    return new LedgerPoint(epoch * EPOCH + 5 + n, Ws39SettledFixtures.hashFor(n));
  }

  private static void apply(Ws56GenesisChainFixtures.Node node, LedgerPoint at, byte[]... txs) {
    node.sink().applyBlock(at, Ws58ChainFixtures.block(txs));
  }

  private static String governanceBytes(GovernanceTracker gov) {
    return HexFormat.of()
        .formatHex(GovStateCheckpointCodec.encode(gov.govState(), gov.delegationState()));
  }

  /**
   * The removed votes are part of the ledger state a rollback restores: upstream keeps them in the
   * {@code Proposals} of the state from before the block. The unregistering block casts no vote on
   * PW, so its undo record holds PW's votes only because the removal recorded them. On the branch
   * where B never unregisters, the restored Yes ratifies.
   */
  @Test
  void aRollbackBelowTheUnregistrationPutsTheVoteBackIntoTheTally(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = boot(dir);
    GovernanceTracker gov = node.wiring().governanceTracker();
    LedgerPoint b1 = point(0, 1);
    LedgerPoint b2 = point(1, 2);
    LedgerPoint b3 = point(1, 3);

    apply(node, b1, RcaRatifyFixtures.committeeAndTwoDRepsTx(), INFO);
    apply(node, b2, withdrawalAndThreeYesVotes());
    Map<Governance.Voter, Governance.Vote> votesAt2 = gov.govState().votesFor(PW);
    assertEquals(Governance.Vote.YES, votesAt2.get(B_VOTER), "fixture: B voted Yes on PW");
    String bytesAt2 = governanceBytes(gov);

    apply(node, b3, unregisterB(), registerBAgainWithItsDelegator());
    assertFalse(
        gov.govState().votesFor(PW).containsKey(B_VOTER),
        "the unregistration removed B's vote, and registering again did not bring it back");
    String bytesAt3 = governanceBytes(gov);

    node.sink().rollbackTo(b2);
    assertEquals(votesAt2, gov.govState().votesFor(PW), "the votes from before the block");
    assertEquals(bytesAt2, governanceBytes(gov), "the governance checkpoint bytes at b2");

    // The same block again gives the same state, to the byte.
    apply(node, b3, unregisterB(), registerBAgainWithItsDelegator());
    assertEquals(bytesAt3, governanceBytes(gov));

    // Another branch from b2, on which B stays registered: 100 of 100 ADA entering 2.
    node.sink().rollbackTo(b2);
    apply(node, point(1, 13));
    apply(node, point(2, 14));
    apply(node, point(3, 15));
    assertEquals(
        DEPOSIT + WITHDRAWAL,
        node.sigma().ledgerState().rewardBalanceOf(RETURN_CRED),
        "B's restored Yes counts on the branch where it never unregistered: PW enacts entering 3");
  }
}
