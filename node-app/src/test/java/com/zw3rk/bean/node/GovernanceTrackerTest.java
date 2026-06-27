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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Increment 6a: the {@link GovernanceTracker} folds each valid transaction body's governance +
 * vote-delegations into the running {@code GovState}/{@code VoteDelegationState}. Exercises the
 * per-transaction fold ({@code applyTxBody}); the block decode + valid-only + idempotency guards in
 * {@code applyBlock} are thin wrappers over the already-tested {@code BlockView}/{@code
 * ConwayBlockBody} decoders.
 */
final class GovernanceTrackerTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** transaction_body { 0: inputs, 20: proposal_procedures [ [deposit, reward, [6], anchor] ] }. */
  private static byte[] proposalBody() {
    return proposalBody(1_000_000L);
  }

  /**
   * A proposal body with an explicit deposit, so different deposits yield distinct tx ids (and
   * hence distinct {@code GovActionId}s — two identical bodies would table under the same key).
   */
  private static byte[] proposalBody(long deposit) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(20)
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(deposit)
            .writeBytes(filled(29, 0xE0))
            .writeArrayHeader(1)
            .writeUInt(6); // gov_action InfoAction
    w.writeArrayHeader(2).writeBytes(filled(8, 1)).writeBytes(filled(32, 2)); // anchor
    return w.toByteArray();
  }

  /** transaction_body { 0: inputs, 4: certificates [ (9, stake_credential, drep) ] }. */
  private static byte[] delegationBody(byte[] staker, byte[] dRep) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(9)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker) // stake_credential = [0, key-hash]
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(dRep) // drep = [0, key-hash]
        .toByteArray();
  }

  /** A body with no governance (just inputs). */
  private static byte[] plainBody() {
    return new CborWriter().writeMapHeader(1).writeUInt(0).writeArrayHeader(0).toByteArray();
  }

  @Test
  void tablesProposalsFromTransactions() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(proposalBody());
    assertEquals(1, t.govState().tabledCount());
  }

  @Test
  void recordsVoteDelegationsFromTransactions() {
    GovernanceTracker t = new GovernanceTracker();
    byte[] staker = filled(28, 0xB1);
    byte[] dRep = filled(28, 0xB2);
    t.applyTxBody(delegationBody(staker, dRep));
    assertTrue(t.delegationState().delegationOf(Credential.keyHash(staker)).isPresent());
  }

  @Test
  void ignoresTransactionsWithoutGovernance() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(plainBody());
    assertEquals(0, t.govState().tabledCount());
    assertTrue(t.delegationState().delegations().isEmpty());
  }

  @Test
  void malformedBodyIsSkippedNotThrown() {
    // A body that is not a valid tx-body map must be skipped (never propagate out and stall the
    // follow loop), and must not accumulate anything.
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(new byte[] {0x01}); // a bare uint, not a map → fromTxBody throws → caught
    assertEquals(0, t.govState().tabledCount());
    assertTrue(t.delegationState().delegations().isEmpty());
  }

  @Test
  void accumulatesAcrossTransactions() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(proposalBody());
    t.applyTxBody(delegationBody(filled(28, 0xC1), filled(28, 0xC2)));
    t.applyTxBody(plainBody());
    assertEquals(1, t.govState().tabledCount());
    assertEquals(1, t.delegationState().delegations().size());
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  // ---- Stage B2: precise rollback across a reorg ----

  @Test
  void rollbackRevertsToTheStateAsOfTheCommonAncestor() {
    GovernanceTracker t = new GovernanceTracker();
    // block @100 tables a proposal; block @200 records a vote-delegation.
    t.applyTxBody(proposalBody());
    t.commitCheckpoint(point(100));
    t.applyTxBody(delegationBody(filled(28, 0xB1), filled(28, 0xB2)));
    t.commitCheckpoint(point(200));
    assertEquals(1, t.govState().tabledCount());
    assertEquals(1, t.delegationState().delegations().size());

    // Reorg to the common ancestor @100: the @200 delegation is undone, the @100 proposal remains.
    t.rollbackTo(point(100));
    assertEquals(1, t.govState().tabledCount(), "the proposal tabled at 100 survives");
    assertTrue(t.delegationState().delegations().isEmpty(), "the delegation at 200 is reverted");
  }

  @Test
  void rollbackBelowAllCheckpointsRestoresTheSeedState() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(proposalBody());
    t.commitCheckpoint(point(100));
    assertEquals(1, t.govState().tabledCount());

    t.rollbackTo(point(50)); // before any applied block ⇒ back to the (empty) seed
    assertEquals(0, t.govState().tabledCount());
    assertTrue(t.delegationState().delegations().isEmpty());
  }

  @Test
  void rollbackPreservesASeededFloor() {
    // A tracker seeded from a snapshot must roll back to the SEED state, not to empty.
    GovernanceTracker seeded = new GovernanceTracker();
    seeded.applyTxBody(proposalBody());
    seeded.commitCheckpoint(point(100));
    GovState seedGov = seeded.govState(); // a state with one tabled proposal, as a "snapshot"

    GovernanceTracker t = new GovernanceTracker(seedGov, VoteDelegationState.EMPTY);
    t.applyTxBody(delegationBody(filled(28, 0xD1), filled(28, 0xD2)));
    t.commitCheckpoint(point(200));
    assertEquals(1, t.delegationState().delegations().size());

    t.rollbackTo(point(120)); // below the only checkpoint ⇒ restore the seed (1 proposal, no deleg)
    assertEquals(1, t.govState().tabledCount());
    assertTrue(t.delegationState().delegations().isEmpty());
  }

  @Test
  void reapplyingForwardAfterARollbackResumesAccumulation() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(proposalBody());
    t.commitCheckpoint(point(100));
    t.applyTxBody(delegationBody(filled(28, 0xE1), filled(28, 0xE2)));
    t.commitCheckpoint(point(200));

    t.rollbackTo(point(100)); // undo @200
    // A different fork block @200' tables another (distinct) proposal.
    t.applyTxBody(proposalBody(2_000_000L));
    t.commitCheckpoint(point(200));
    assertEquals(2, t.govState().tabledCount(), "the new branch's proposal accumulates on top");
    assertTrue(
        t.delegationState().delegations().isEmpty(), "the old branch's delegation stayed gone");
  }

  @Test
  void forwardRollbackIsANoOp() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(proposalBody());
    t.commitCheckpoint(point(100));
    t.rollbackTo(point(150)); // "rollback" to a later point is not a rewind
    assertEquals(1, t.govState().tabledCount());
  }

  // ---- residual 2: byte-exact GovActionState meta for a post-snapshot proposal ----

  @Test
  void recordsGovActionStateMetaForFollowedProposal() {
    // A meta-capturing tracker (slot→epoch + govActionLifetime) records each followed-block
    // proposal's gasProposedIn (the epoch) + the verbatim gasProposalProcedure + gasExpiresAfter =
    // proposedIn + lifetime — the byte-exact GovActionState fields for GetProposals (residual 2).
    long lifetime = 30;
    long epoch = 305;
    GovernanceTracker t =
        new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY, slot -> epoch, lifetime);
    byte[] body = proposalBody();
    t.applyTxBody(body, epoch);

    // The proposal is tabled under (txId, 0); its meta must carry the verbatim procedure + epochs.
    var ids = t.govState().postSnapshotProposalIds();
    assertEquals(1, ids.size(), "one post-snapshot proposal recorded with meta");
    var meta = t.govState().proposalMeta(ids.get(0)).orElseThrow();
    assertEquals(epoch, meta.proposedIn(), "gasProposedIn = the epoch the proposal was tabled in");
    assertEquals(epoch + lifetime, meta.expiresAfter(), "gasExpiresAfter = proposedIn + lifetime");
    // The captured procedure is the verbatim proposal_procedure from the body (the single key-20
    // item): [deposit, reward_account(29), [6], anchor]. Re-derive it independently and compare.
    byte[] expectedProcedure =
        new CborWriter()
            .writeArrayHeader(4)
            .writeUInt(1_000_000L)
            .writeBytes(filled(29, 0xE0))
            .writeArrayHeader(1)
            .writeUInt(6)
            .writeArrayHeader(2)
            .writeBytes(filled(8, 1))
            .writeBytes(filled(32, 2))
            .toByteArray();
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        expectedProcedure, meta.rawProcedure(), "gasProposalProcedure captured verbatim");
  }

  @Test
  void metaCaptureDisabledWithoutSlotToEpoch() {
    // The default tracker (no slot→epoch) records NO meta — post-snapshot proposals stay out of the
    // byte-exact GetProposals path (the legacy behaviour), tabled but without GovActionState meta.
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(proposalBody());
    assertEquals(1, t.govState().tabledCount());
    assertTrue(
        t.govState().postSnapshotProposalIds().isEmpty(), "no meta recorded without slot→epoch");
  }
}
