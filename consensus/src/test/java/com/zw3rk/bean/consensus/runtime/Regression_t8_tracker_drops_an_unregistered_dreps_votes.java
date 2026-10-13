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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Defect T8 in the node's own governance fold: a DRep that unregisters takes its votes on every
 * tabled action with it.
 *
 * <p>The rule (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:610-625}; {@code
 * cardano-ledger-conway-1.22.1.0} {@code Rules/Gov.hs:622-637}, the same text): GOV adds the
 * transaction's votes ({@code :611-613}) and then {@code cleanupProposalVotes} removes from {@code
 * gasDRepVotes} of <em>every</em> proposal the credential of each {@code UnRegDRepTxCert} among the
 * transaction's certificates ({@code :614-625}). LEDGER runs GOV once per transaction, after CERTS
 * ({@code Rules/Ledger.hs:410-433}; relays {@code :424-447}), so the order that matters is the
 * order of the transactions: a vote of an earlier transaction, or of the unregistering transaction
 * itself, goes; a vote of a later transaction (the DRep registered again) stands. A DRep without a
 * vote is in the ratio's total only ({@code Rules/Ratify.hs:269-272} in both).
 *
 * <p>The tracker only ever added votes ({@code GovState.applyAll}), so RATIFY read a vote the chain
 * had removed as soon as the DRep registered again and had stake delegated to it. The removal also
 * reaches actions the block never votes on, so the block's undo record must hold what those actions
 * held, or a rollback restores the state without the votes.
 */
final class Regression_t8_tracker_drops_an_unregistered_dreps_votes {

  private static final byte[] D = fill(28, 0xD1);
  private static final byte[] E = fill(28, 0xE1);
  private static final byte[] POOL = fill(28, 0x51);
  private static final byte[] CC_HOT = fill(28, 0xC1);

  private static final Voter D_VOTER = new Voter(Role.DREP_KEY, D);
  private static final Voter D_AS_SCRIPT = new Voter(Role.DREP_SCRIPT, D);
  private static final Voter E_VOTER = new Voter(Role.DREP_KEY, E);
  private static final Voter POOL_VOTER = new Voter(Role.POOL_KEY, POOL);
  private static final Voter CC_VOTER = new Voter(Role.CC_HOT_KEY, CC_HOT);

  /** Voter roles and votes of the Conway CDDL. */
  private static final int CC_HOT_KEY = 0;

  private static final int DREP_KEY = 2;
  private static final int DREP_SCRIPT = 3;
  private static final int POOL_KEY = 4;
  private static final int NO = 0;
  private static final int YES = 1;

  private static final byte[] PROPOSALS = infoActionsTx(1, 2);
  private static final GovActionId P = new GovActionId(ConwayTx.txId(PROPOSALS), 0);
  private static final GovActionId Q = new GovActionId(ConwayTx.txId(PROPOSALS), 1);

  /** What every voter but D holds on P; nobody but D votes on Q. */
  private static final Map<Voter, Vote> OTHERS_ON_P =
      Map.of(E_VOTER, Vote.NO, POOL_VOTER, Vote.YES, CC_VOTER, Vote.YES, D_AS_SCRIPT, Vote.YES);

  /**
   * Slot 10 tables P and Q and registers D and E. Slot 20 votes: D Yes on P and Q, E No on P, and
   * on P a pool, a committee member and the script DRep whose hash equals D's key hash.
   */
  private static GovernanceTracker voted() {
    return voted(new GovernanceTracker());
  }

  private static GovernanceTracker voted(GovernanceTracker t) {
    t.applyBlock(point(10), conwayBlock(PROPOSALS, registerTx(2, D, E)));
    t.applyBlock(
        point(20),
        conwayBlock(
            voteTx(3, DREP_KEY, D, YES, P, Q),
            voteTx(4, DREP_KEY, E, NO, P),
            voteTx(5, POOL_KEY, POOL, YES, P),
            voteTx(6, CC_HOT_KEY, CC_HOT, YES, P),
            voteTx(7, DREP_SCRIPT, D, YES, P)));
    return t;
  }

  private static Map<Voter, Vote> withD(Vote vote) {
    Map<Voter, Vote> all = new java.util.HashMap<>(OTHERS_ON_P);
    all.put(D_VOTER, vote);
    return all;
  }

  // ---- the defect ------------------------------------------------------------------------------

  /**
   * {@code Gov.hs:619-625}: {@code mapProposals}, every tabled action, {@code gasDRepVotes} only.
   */
  @Test
  void aDRepThatUnregistersLosesItsVotesOnEveryTabledAction() {
    GovernanceTracker t = voted();
    assertEquals(withD(Vote.YES), t.govState().votesFor(P), "fixture: D voted on P");
    assertEquals(Map.of(D_VOTER, Vote.YES), t.govState().votesFor(Q), "fixture: and on Q");

    t.applyBlock(point(30), conwayBlock(unregisterTx(8, D)));

    assertEquals(
        OTHERS_ON_P,
        t.govState().votesFor(P),
        "D's vote is gone; the other DRep's, the pool's, the committee's and the script DRep's"
            + " with the same hash stay");
    assertEquals(Map.of(), t.govState().votesFor(Q), "and on the action only D had voted on");
  }

  /**
   * {@code Rules/Ledger.hs:410-433}: GOV runs per transaction. The vote of a transaction before the
   * unregistering one goes with the rest.
   */
  @Test
  void aVoteOfAnEarlierTransactionOfTheSameBlockGoes() {
    GovernanceTracker t = voted();
    t.applyBlock(point(30), conwayBlock(voteTx(8, DREP_KEY, D, NO, P), unregisterTx(9, D)));
    assertEquals(OTHERS_ON_P, t.govState().votesFor(P), "the No cast one transaction earlier");
    assertEquals(Map.of(), t.govState().votesFor(Q));
  }

  /**
   * The vote of a transaction after the unregistering one stands: by then the DRep has registered
   * again, and that transaction's GOV has no {@code UnRegDRepTxCert} to clean up after.
   */
  @Test
  void aVoteOfALaterTransactionOfTheSameBlockStands() {
    GovernanceTracker t = voted();
    t.applyBlock(
        point(30),
        conwayBlock(unregisterTx(8, D), registerTx(9, D), voteTx(10, DREP_KEY, D, NO, P)));
    assertEquals(
        withD(Vote.NO), t.govState().votesFor(P), "the vote cast after registering again counts");
    assertEquals(Map.of(), t.govState().votesFor(Q), "the vote from before the unregistration");
  }

  /**
   * {@code Gov.hs:611-613}: the cleanup wraps the fold that adds the transaction's own votes, and
   * {@code :614-618} collects every {@code UnRegDRepTxCert} of the transaction whatever follows it.
   * A transaction that unregisters a DRep, registers it again and votes as it leaves no vote.
   */
  @Test
  void aVoteCastByTheUnregisteringTransactionItselfGoes() {
    GovernanceTracker t = voted();
    t.applyBlock(
        point(30),
        conwayBlock(unregisterRegisterAndVoteTx(8, D, NO, P), voteTx(9, DREP_KEY, E, YES, Q)));
    assertEquals(OTHERS_ON_P, t.govState().votesFor(P), "D's own vote of that transaction");
    assertEquals(
        Map.of(E_VOTER, Vote.YES),
        t.govState().votesFor(Q),
        "D's earlier vote is gone; the vote the next transaction casts is folded");
  }

  /** The closure of an Endorser Block is folded by the same rule, before the block's own bodies. */
  @Test
  void anUnregistrationInAnEndorserBlockClosureDropsTheVotesBeforeTheBlocksOwnTransactions() {
    GovernanceTracker t = voted();
    t.applyBlock(
        point(30),
        conwayBlock(voteTx(10, DREP_KEY, D, NO, P)),
        List.of(unregisterTx(8, D), registerTx(9, D)));
    assertEquals(withD(Vote.NO), t.govState().votesFor(P), "cast after the closure registered D");
    assertEquals(Map.of(), t.govState().votesFor(Q), "removed by the closure's unregistration");
  }

  /** The single-transaction fold ({@code applyTxBody}) removes them too, and undoes it. */
  @Test
  void theSingleTransactionFoldDropsThemAndARollbackPutsThemBack() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(PROPOSALS);
    t.applyTxBody(registerTx(2, D, E));
    t.applyTxBody(voteTx(3, DREP_KEY, D, YES, P, Q));
    t.commitCheckpoint(point(10));

    t.applyTxBody(unregisterTx(4, D));
    t.commitCheckpoint(point(20));
    assertEquals(Map.of(), t.govState().votesFor(P));
    assertEquals(Map.of(), t.govState().votesFor(Q));

    t.rollbackTo(point(10));
    assertEquals(Map.of(D_VOTER, Vote.YES), t.govState().votesFor(P));
    assertEquals(Map.of(D_VOTER, Vote.YES), t.govState().votesFor(Q));
  }

  // ---- the undo record -------------------------------------------------------------------------

  /**
   * A rollback puts the whole state from before the block back. The unregistering block votes on
   * nothing, so the votes it removes are in its undo record only because the removal put them
   * there.
   */
  @Test
  void aRollbackBelowTheUnregistrationRestoresTheVotes() {
    GovernanceTracker t = voted();
    String before = bytes(t);
    byte[] unregistration = conwayBlock(unregisterTx(8, D));

    t.applyBlock(point(30), unregistration);
    String after = bytes(t);
    assertFalse(before.equals(after), "the unregistration changed the governance state");
    assertEquals(OTHERS_ON_P, t.govState().votesFor(P), "the block removed D's vote on P");
    assertEquals(Map.of(), t.govState().votesFor(Q), "and on Q, which the block never names");
    assertEquals(
        Optional.of(withD(Vote.YES)),
        t.govStateAt(point(20)).map(g -> g.votesFor(P)),
        "the read-only view of the block before still has D's vote");
    assertEquals(
        Optional.of(Map.of(D_VOTER, Vote.YES)), t.govStateAt(point(20)).map(g -> g.votesFor(Q)));

    t.rollbackTo(point(20));
    assertEquals(withD(Vote.YES), t.govState().votesFor(P), "D's vote on P is back");
    assertEquals(Map.of(D_VOTER, Vote.YES), t.govState().votesFor(Q), "and on Q");
    assertEquals(before, bytes(t), "the governance checkpoint bytes of the block before");

    t.applyBlock(point(30), unregistration);
    assertEquals(after, bytes(t), "the same block again gives the same state, to the byte");
  }

  /** Two blocks down: the unregistration, then a block that votes on the same action. */
  @Test
  void aRollbackAcrossTwoBlocksRestoresTheVotesFromBeforeBoth() {
    GovernanceTracker t = voted();
    String before = bytes(t);
    t.applyBlock(point(30), conwayBlock(unregisterTx(8, D)));
    t.applyBlock(point(40), conwayBlock(registerTx(9, D), voteTx(10, DREP_KEY, D, NO, P)));
    assertEquals(withD(Vote.NO), t.govState().votesFor(P));

    t.rollbackTo(point(30));
    assertEquals(OTHERS_ON_P, t.govState().votesFor(P), "at the unregistration: no vote of D");

    t.rollbackTo(point(20));
    assertEquals(withD(Vote.YES), t.govState().votesFor(P));
    assertEquals(before, bytes(t));
  }

  // ---- the valid neighbours --------------------------------------------------------------------

  /** A block that unregisters no DRep leaves every vote where it is. */
  @Test
  void aBlockThatUnregistersNoDRepLeavesEveryVote() {
    GovernanceTracker t = voted();
    t.applyBlock(
        point(30), conwayBlock(registerTx(8, fill(28, 0xF1)), voteTx(9, DREP_KEY, E, YES, Q)));
    assertEquals(withD(Vote.YES), t.govState().votesFor(P));
    assertEquals(Map.of(D_VOTER, Vote.YES, E_VOTER, Vote.YES), t.govState().votesFor(Q));
  }

  /** Another DRep's unregistration does not touch D's votes. */
  @Test
  void theUnregistrationOfAnotherDRepLeavesThisOnesVotes() {
    GovernanceTracker t = voted();
    t.applyBlock(point(30), conwayBlock(unregisterTx(8, E)));
    assertEquals(Vote.YES, t.govState().votesFor(P).get(D_VOTER));
    assertEquals(Map.of(D_VOTER, Vote.YES), t.govState().votesFor(Q));
  }

  /** The timed fold ({@code -Dcardano.bean.sync.timers}) is the same fold. */
  @Test
  void aTimedFoldDropsTheSameVotes() {
    GovernanceTracker plain = voted();
    GovernanceTracker timed = new GovernanceTracker();
    timed.setFoldTimer(
        new GovernanceTracker.FoldTimer() {
          @Override
          public void mark() {}

          @Override
          public void lap(Part part) {}
        });
    voted(timed);
    byte[] block =
        conwayBlock(unregisterTx(8, D), registerTx(9, D), voteTx(10, DREP_KEY, D, NO, P));
    plain.applyBlock(point(30), block);
    timed.applyBlock(point(30), block);
    assertEquals(withD(Vote.NO), timed.govState().votesFor(P));
    assertEquals(Map.of(), timed.govState().votesFor(Q));
    assertEquals(bytes(plain), bytes(timed), "the governance checkpoint bytes");
    plain.rollbackTo(point(20));
    timed.rollbackTo(point(20));
    assertEquals(bytes(plain), bytes(timed), "and after a rollback below the unregistration");
    assertEquals(Map.of(D_VOTER, Vote.YES), timed.govState().votesFor(Q));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static String bytes(GovernanceTracker t) {
    return HexFormat.of()
        .formatHex(GovStateCheckpointCodec.encode(t.govState(), t.delegationState()));
  }

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    hash[0] = (byte) slot;
    return new LedgerPoint(slot, hash);
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * {@code transaction_body { 0: [], 1: [], 2: fee, ... }} with {@code extraKeys} more pairs to
   * come. The fee tells two otherwise equal bodies apart.
   */
  private static CborWriter body(long fee, int extraKeys) {
    return new CborWriter()
        .writeMapHeader(3 + extraKeys)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(fee);
  }

  private static CborWriter credential(CborWriter w, byte[] keyHash) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(keyHash);
  }

  /** {@code reg_drep_cert = (16, drep_credential, coin, anchor / nil)}. */
  private static CborWriter regDRep(CborWriter w, byte[] drep) {
    return credential(w.writeArrayHeader(4).writeUInt(16), drep).writeUInt(2_000_000L).writeNull();
  }

  /** {@code unreg_drep_cert = (17, drep_credential, coin)}. */
  private static CborWriter unregDRep(CborWriter w, byte[] drep) {
    return credential(w.writeArrayHeader(3).writeUInt(17), drep).writeUInt(2_000_000L);
  }

  private static byte[] registerTx(long fee, byte[]... dreps) {
    CborWriter w = body(fee, 1).writeUInt(4).writeArrayHeader(dreps.length);
    for (byte[] drep : dreps) {
      regDRep(w, drep);
    }
    return w.toByteArray();
  }

  private static byte[] unregisterTx(long fee, byte[] drep) {
    return unregDRep(body(fee, 1).writeUInt(4).writeArrayHeader(1), drep).toByteArray();
  }

  /**
   * {@code voting_procedures = { voter => { gov_action_id => [vote, anchor / nil] } }} for one
   * voter casting the same vote on each of {@code actions}.
   */
  private static CborWriter votes(
      CborWriter w, int role, byte[] voter, int vote, GovActionId... actions) {
    w.writeMapHeader(1).writeArrayHeader(2).writeUInt(role).writeBytes(voter);
    w.writeMapHeader(actions.length);
    for (GovActionId action : actions) {
      w.writeArrayHeader(2).writeBytes(action.txId()).writeUInt(action.index());
      w.writeArrayHeader(2).writeUInt(vote).writeNull();
    }
    return w;
  }

  private static byte[] voteTx(long fee, int role, byte[] voter, int vote, GovActionId... actions) {
    return votes(body(fee, 1).writeUInt(19), role, voter, vote, actions).toByteArray();
  }

  /** One transaction: {@code unreg_drep}, {@code reg_drep}, and the DRep's vote on one action. */
  private static byte[] unregisterRegisterAndVoteTx(
      long fee, byte[] drep, int vote, GovActionId action) {
    CborWriter w = body(fee, 2).writeUInt(4).writeArrayHeader(2);
    unregDRep(w, drep);
    regDRep(w, drep);
    return votes(w.writeUInt(19), DREP_KEY, drep, vote, action).toByteArray();
  }

  /** {@code proposal_procedure = [deposit, reward_account, [6], anchor]}: {@code n} InfoActions. */
  private static byte[] infoActionsTx(long fee, int n) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    CborWriter w = body(fee, 1).writeUInt(20).writeArrayHeader(n);
    for (int i = 0; i < n; i++) {
      w.writeArrayHeader(4).writeUInt(100L).writeBytes(rewardAccount);
      w.writeArrayHeader(1).writeUInt(6);
      w.writeArrayHeader(2).writeText("u" + i).writeBytes(fill(32, i + 1));
    }
    return w.toByteArray();
  }

  /** A Conway block: {@code [7, [header, bodies, witness sets, auxiliary data, invalid]]}. */
  private static byte[] conwayBlock(byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header())
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static byte[] header() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }
}
