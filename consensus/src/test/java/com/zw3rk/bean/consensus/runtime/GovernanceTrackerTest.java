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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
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

  /** An {@code n}-byte array with {@code i} encoded in the leading bytes — distinct per {@code i}. */
  private static byte[] indexed(int n, int i) {
    byte[] a = new byte[n];
    a[0] = (byte) (i >>> 24);
    a[1] = (byte) (i >>> 16);
    a[2] = (byte) (i >>> 8);
    a[3] = (byte) i;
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

  /**
   * transaction_body { 0: inputs, 19: voting_procedures { [2,voterHash]: { [txId,idx]: [vote, nil] }
   * } } — a single DRep-key vote (role tag 2) on one existing gov-action id.
   */
  private static byte[] voteBody(byte[] txId, int actionIndex, byte[] voterHash, int voteValue) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeArrayHeader(0) // inputs
        .writeUInt(19)
        .writeMapHeader(1) // one voter
        .writeArrayHeader(2)
        .writeUInt(2) // voter tag: DREP_KEY
        .writeBytes(voterHash)
        .writeMapHeader(1) // one action voted on
        .writeArrayHeader(2)
        .writeBytes(txId)
        .writeUInt(actionIndex)
        .writeArrayHeader(2) // voting_procedure = [vote, anchor/nil]
        .writeUInt(voteValue)
        .writeNull()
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

  /**
   * Regression (task #27): the skip above must not be untraceable. Before this fix a dropped body
   * left exactly one stderr line and nothing else — no counter, no way for any caller to ask "has
   * this tracker's view ever been degraded?" — so the checkpoints it goes on to commit look exactly
   * as trustworthy as a tracker that dropped nothing. {@link GovernanceTracker#droppedTxCount()} and
   * {@link GovernanceTracker#lastDropReason()} are the fix: a permanent, queryable record that
   * survives long after the stderr line has scrolled away.
   */
  @Test
  void malformedBodySkipIsCountedAndReasoned() {
    GovernanceTracker t = new GovernanceTracker();
    assertEquals(0, t.droppedTxCount(), "a fresh tracker has dropped nothing");
    assertEquals("", t.lastDropReason());

    t.applyTxBody(new byte[] {0x01}); // undecodable as a tx-body map

    // applyTxBody makes two independent decode attempts against the same body (governance, then
    // delegation certs) — both genuinely fail on this input, so both are counted.
    assertEquals(2, t.droppedTxCount(), "both the failed governance AND delegation decode count");
    assertTrue(
        t.lastDropReason().contains("delegation certs"),
        "the reason names the most recent failure: " + t.lastDropReason());
  }

  /**
   * (+) The correct case pinned alongside the regression: a tx that folds cleanly must not be
   * counted as a drop — the counter is not a false alarm.
   */
  @Test
  void cleanFoldLeavesTheDropCounterAtZero() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(proposalBody());
    t.applyTxBody(delegationBody(filled(28, 0xF1), filled(28, 0xF2)));
    t.applyTxBody(plainBody());
    assertEquals(0, t.droppedTxCount(), "nothing here failed to decode");
    assertEquals("", t.lastDropReason());
  }

  /**
   * A reorg must not make a real, already-occurred drop disappear from the count (mirrors {@code
   * SigmaFoldCensus}'s deliberate non-rollback: a decode failure is evidence of a bug in this
   * tracker's own decode path, which stays true regardless of which fork ends up canonical).
   */
  @Test
  void droppedCountSurvivesARollback() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(proposalBody());
    t.commitCheckpoint(point(100));
    t.applyTxBody(new byte[] {0x01}); // dropped (both decode attempts fail on this body)
    t.commitCheckpoint(point(200));
    assertEquals(2, t.droppedTxCount());

    t.rollbackTo(point(100)); // undoes the @200 checkpoint the drops happened under

    assertEquals(2, t.droppedTxCount(), "a past drop is a fact about this run, not this fork");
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
  void historicalGovernanceProjectionDoesNotMutateTheLiveTip() {
    GovernanceTracker tracker = new GovernanceTracker();
    tracker.applyTxBody(proposalBody(1_000_000L));
    tracker.commitCheckpoint(point(100));
    tracker.applyTxBody(proposalBody(2_000_000L));
    tracker.commitCheckpoint(point(200));

    assertEquals(1, tracker.govStateAt(point(100)).orElseThrow().tabledCount());
    assertEquals(2, tracker.govState().tabledCount(), "the speculative read leaves live state");
  }

  @Test
  void historicalGovernanceProjectionFailsClosedOutsideTheJournal() {
    GovernanceTracker tracker = new GovernanceTracker();
    tracker.applyTxBody(proposalBody());
    tracker.commitCheckpoint(point(100));

    assertTrue(tracker.govStateAt(point(50)).isEmpty());
  }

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
        new GovernanceTracker(
            GovState.EMPTY, VoteDelegationState.EMPTY, slot -> epoch, () -> lifetime);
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
  void expiryUsesTheCurrentlyEnactedLifetimeAfterAParameterChange() {
    // #98 / residual: govActionLifetime is governance-updatable. If a ParameterChange enacts a NEW
    // lifetime (L0 → L1) between the snapshot point and a proposal tabled afterward,
    // gasExpiresAfter
    // for that later proposal must use the CURRENTLY-ENACTED L1, not the stale snapshot L0
    // (cardano-ledger Gov.addAction: gasExpiresAfter = currentEpoch + pp ^. ppGovActionLifetimeL,
    // where pp is the enacted params at the action). The tracker reads the lifetime through a
    // supplier each fold; flipping it here models the enactment having written through to the
    // served PParams (the production supplier reads it back from snapshotQueryState).
    long l0 = 6;
    long l1 = 14; // a ParameterChange enacts a different lifetime
    long epochE = 410;
    // A mutable holder the supplier reads — stands in for the live served-pparams lifetime.
    long[] effectiveLifetime = {l0};
    GovernanceTracker t =
        new GovernanceTracker(
            GovState.EMPTY, VoteDelegationState.EMPTY, slot -> epochE, () -> effectiveLifetime[0]);

    // The ParameterChange has enacted (L0 → L1) BEFORE this proposal is tabled at epoch E.
    effectiveLifetime[0] = l1;
    t.applyTxBody(proposalBody(), epochE);

    var ids = t.govState().postSnapshotProposalIds();
    assertEquals(1, ids.size(), "one post-snapshot proposal recorded with meta");
    var meta = t.govState().proposalMeta(ids.get(0)).orElseThrow();
    assertEquals(epochE, meta.proposedIn(), "gasProposedIn = the epoch the proposal was tabled in");
    // Hand-derived from the ledger rule: 410 + 14 = 424 (NOT the stale 410 + 6 = 416).
    assertEquals(
        epochE + l1,
        meta.expiresAfter(),
        "gasExpiresAfter must use the currently-enacted lifetime (L1), not the snapshot's L0");
  }

  @Test
  void expiryUsesTheSnapshotLifetimeWhenNoParameterChange() {
    // Negative / unchanged: with no ParameterChange the supplier keeps returning the snapshot
    // value,
    // so a followed-block proposal expires at E + L0 — the existing behaviour is preserved exactly.
    long l0 = 6;
    long epochE = 410;
    long[] effectiveLifetime = {l0};
    GovernanceTracker t =
        new GovernanceTracker(
            GovState.EMPTY, VoteDelegationState.EMPTY, slot -> epochE, () -> effectiveLifetime[0]);

    t.applyTxBody(proposalBody(), epochE); // no enactment flips the lifetime

    var ids = t.govState().postSnapshotProposalIds();
    assertEquals(1, ids.size());
    var meta = t.govState().proposalMeta(ids.get(0)).orElseThrow();
    assertEquals(epochE + l0, meta.expiresAfter(), "unchanged lifetime ⇒ E + L0");
  }

  @Test
  void snapshotTabledProposalsAreUnaffectedByALaterLifetimeChange() {
    // A proposal that predates the snapshot carries its OWN gasExpiresAfter (frozen at the lifetime
    // in force when it was tabled); a later govActionLifetime change must not rewrite it — only
    // proposals the followed chain tables AFTER the change use the live lifetime. Build a seed
    // GovState whose proposal was tabled at L0, then seed a tracker with a DIFFERENT live lifetime,
    // table a new proposal, and assert the seed proposal's expiry is unchanged.
    long l0 = 6;
    long seedEpoch = 300;
    GovernanceTracker seedTracker =
        new GovernanceTracker(
            GovState.EMPTY, VoteDelegationState.EMPTY, slot -> seedEpoch, () -> l0);
    seedTracker.applyTxBody(proposalBody(), seedEpoch); // the pre-snapshot proposal (expiry 300+6)
    GovState seed = seedTracker.govState();
    var seedIds = seed.postSnapshotProposalIds();
    assertEquals(1, seedIds.size());
    var seedId = seedIds.get(0);
    assertEquals(seedEpoch + l0, seed.proposalMeta(seedId).orElseThrow().expiresAfter());

    long liveLifetime = 99; // a DIFFERENT live lifetime after the snapshot
    long epochE = 305;
    GovernanceTracker t =
        new GovernanceTracker(seed, VoteDelegationState.EMPTY, slot -> epochE, () -> liveLifetime);
    t.applyTxBody(
        proposalBody(2_000_000L), epochE); // a NEW, post-snapshot proposal (distinct txId)

    // The seed proposal keeps its frozen expiry — the live lifetime change does not rewrite it.
    assertEquals(
        seedEpoch + l0,
        t.govState().proposalMeta(seedId).orElseThrow().expiresAfter(),
        "snapshot proposal's expiry is frozen, not rewritten by the new lifetime");
    // The new proposal (the one not in the seed) uses the live lifetime.
    var newId =
        t.govState().postSnapshotProposalIds().stream()
            .filter(id -> id != seedId)
            .findFirst()
            .orElseThrow();
    assertEquals(
        epochE + liveLifetime,
        t.govState().proposalMeta(newId).orElseThrow().expiresAfter(),
        "the post-snapshot proposal uses the live lifetime");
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

  // ---- #28: delta-based checkpoints (bounded retention, still exact) ---------------------------

  /**
   * The {@code i}-th (1-based) block's proposal + vote-delegation, applied to {@code t} and
   * committed at {@code point(i * 10)}. Deterministic so a fresh {@link GovernanceTracker} replayed
   * to the same {@code i} always reaches byte-identical governance content.
   */
  private static void applyBlockI(GovernanceTracker t, int i) {
    t.applyTxBody(proposalBody(2_000_000L + i));
    t.applyTxBody(delegationBody(indexed(28, i), indexed(28, 900_000 + i)));
    t.commitCheckpoint(point(i * 10L));
  }

  /** A fresh tracker (bounded history {@code k}) replayed forward through block {@code n}. */
  private static GovernanceTracker buildTrackerUpTo(int n, int k) {
    GovernanceTracker t = new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY, k);
    for (int i = 1; i <= n; i++) {
      applyBlockI(t, i);
    }
    return t;
  }

  /**
   * The GROUND-TRUTH governance state after exactly {@code n} blocks — folded independently of
   * {@link GovernanceTracker} (no history, no rollback machinery at all) so it cannot share a bug
   * with the code under test.
   */
  private static GovState expectedGovAt(int n) {
    GovState g = GovState.EMPTY;
    for (int i = 1; i <= n; i++) {
      byte[] body = proposalBody(2_000_000L + i);
      g = g.applyTx(ConwayTx.txId(body), Governance.fromTxBody(body));
    }
    return g;
  }

  /** As {@link #expectedGovAt}, for the vote-delegation state. */
  private static VoteDelegationState expectedDelAt(int n) {
    VoteDelegationState d = VoteDelegationState.EMPTY;
    for (int i = 1; i <= n; i++) {
      byte[] body = delegationBody(indexed(28, i), indexed(28, 900_000 + i));
      d = d.applyTx(DelegationCerts.fromTxBody(body));
    }
    return d;
  }

  /**
   * Compare two independently-decoded {@link GovState}s. NOT plain {@code Map.equals}: {@code
   * ProposalProcedure} does not override {@code equals} (its {@code rewardAccount byte[]} compares
   * by reference), so two states built from separate decodes of logically-identical bytes would
   * spuriously differ. Compare the tabled ids (safe: {@code GovActionId} has a content-based {@code
   * equals}) plus each proposal's semantic fields by value, and the votes map directly ({@code
   * Voter}/{@code Vote} both compare safely).
   */
  private static void assertGovStateMatches(GovState expected, GovState actual, String at) {
    assertEquals(
        expected.tabledProposals().keySet(), actual.tabledProposals().keySet(), "tabled ids " + at);
    expected
        .tabledProposals()
        .forEach(
            (id, expectedProc) -> {
              Governance.ProposalProcedure actualProc = actual.tabledProposals().get(id);
              assertEquals(expectedProc.deposit(), actualProc.deposit(), "deposit " + at);
              assertArrayEquals(
                  expectedProc.rewardAccount(), actualProc.rewardAccount(), "rewardAccount " + at);
            });
    assertEquals(expected.votes(), actual.votes(), "votes " + at);
  }

  /** {@code Credential}/{@code DRep} both compare by value, so plain {@code Map/Set.equals} works. */
  private static void assertDelegationStateMatches(
      VoteDelegationState expected, VoteDelegationState actual, String at) {
    assertEquals(expected.delegations(), actual.delegations(), "delegations " + at);
    assertEquals(expected.registeredDReps(), actual.registeredDReps(), "registered DReps " + at);
  }

  @Test
  void rollbackIsExactAcrossTheFullHistoryWindowIncludingTheOldestRetainedPoint() {
    // k is small here only for test speed; the mechanism under test (delta merge + GovState/
    // VoteDelegationState.restore) is exactly the code path production runs at k = 2160.
    int k = 20;
    int totalBlocks = k + 7; // push several checkpoints out of the bounded window
    // A target just below the tip, one in the middle, and — the case #28 must get exactly right —
    // the OLDEST point still inside the retained window (one past this falls back to the seed, an
    // already-covered case: rollbackBelowAllCheckpointsRestoresTheSeedState).
    int[] targets = {totalBlocks - 1, totalBlocks - (k / 2), totalBlocks - k + 1};
    for (int targetIndex : targets) {
      GovernanceTracker t = buildTrackerUpTo(totalBlocks, k);
      t.rollbackTo(point(targetIndex * 10L));

      String at = "(target block " + targetIndex + " of " + totalBlocks + ", k=" + k + ")";
      assertGovStateMatches(expectedGovAt(targetIndex), t.govState(), at);
      assertDelegationStateMatches(expectedDelAt(targetIndex), t.delegationState(), at);
    }
  }

  @Test
  void checkpointRetentionIsBoundedByTouchedKeysNotStateSizeTimesHistory() {
    // Seed a LARGE pre-existing governance/delegation state — the mainnet shape #28's evidence
    // showed (tens of thousands of live delegations). Before #28, EVERY retained checkpoint pinned a
    // full copy of maps this size; after #28 a checkpoint only retains what its block(s) touch.
    int seedSize = 5_000;
    int maxHistory = 50; // small for test speed; the retention SHAPE is the same at k = 2160

    Map<Governance.GovActionId, Governance.ProposalProcedure> bigTabled = new LinkedHashMap<>();
    Map<Credential, DelegationCerts.DRep> bigDelegations = new LinkedHashMap<>();
    for (int i = 0; i < seedSize; i++) {
      bigTabled.put(
          new Governance.GovActionId(indexed(32, i), 0),
          new Governance.ProposalProcedure(
              1_000_000L, indexed(29, i), new Governance.GovAction.InfoAction()));
      bigDelegations.put(
          Credential.keyHash(indexed(28, seedSize + i)),
          new DelegationCerts.DRep.Credentialed(Credential.keyHash(indexed(28, 2 * seedSize + i))));
    }
    GovState bigSeedGov = GovState.seeded(bigTabled, Map.of());
    VoteDelegationState bigSeedDel = VoteDelegationState.ofDelegations(bigDelegations);

    GovernanceTracker t = new GovernanceTracker(bigSeedGov, bigSeedDel, maxHistory);
    for (int i = 0; i < maxHistory; i++) {
      // Re-delegate an ALREADY-SEEDED staker (exercises "undo restores a real prior value", not just
      // "undo removes a newly-added key") and table one new proposal, one block at a time.
      t.applyTxBody(delegationBody(indexed(28, seedSize + i), indexed(28, 700_000 + i)));
      t.applyTxBody(proposalBody(3_000_000L + i));
      t.commitCheckpoint(point((i + 1) * 10L));
    }

    int retained = t.retainedDeltaEntryCount();
    // 3 touched entries/block (1 delegation + 1 tabled proposal + its always-recorded, here-empty
    // meta slot) × maxHistory checkpoints — bounded by TRAFFIC, with headroom.
    assertTrue(
        retained <= maxHistory * 4,
        "retained delta entries must scale with touched keys, not state size: was " + retained);
    assertTrue(
        retained < seedSize,
        "retention must not scale with the seeded state size (" + seedSize + "): was " + retained);
    // Rollback must still be exact even with a large seed sitting underneath the bounded window —
    // #28 must not have traded memory for correctness. Each touch RE-delegates an already-seeded
    // staker (updates its target, doesn't add a key), so the delegation COUNT never changes; what
    // must be exact is which target each touched staker resolves to on either side of the target.
    int splitIndex = maxHistory / 2; // blocks [0, splitIndex) retained, [splitIndex, maxHistory) undone
    t.rollbackTo(point(splitIndex * 10L));
    assertEquals(
        seedSize,
        t.delegationState().delegations().size(),
        "rollback changes delegation TARGETS, never the key count, here");

    Credential revertedStaker = Credential.keyHash(indexed(28, seedSize + (maxHistory - 1)));
    assertEquals(
        Optional.of(
            new DelegationCerts.DRep.Credentialed(
                Credential.keyHash(indexed(28, 2 * seedSize + (maxHistory - 1))))),
        t.delegationState().delegationOf(revertedStaker),
        "a staker re-delegated AFTER the rollback target reverts to its original seed delegation");

    Credential keptStaker = Credential.keyHash(indexed(28, seedSize));
    assertEquals(
        Optional.of(new DelegationCerts.DRep.Credentialed(Credential.keyHash(indexed(28, 700_000)))),
        t.delegationState().delegationOf(keptStaker),
        "a staker re-delegated AT/BEFORE the rollback target keeps its re-delegation");
  }

  @Test
  void mergedRollbackOverridesUseTheEarliestUndoneTouchNotTheLatest() {
    // Every other rollback test above touches a DISTINCT id/staker per block, so there is never more
    // than one checkpoint's undo delta to consult per key — a merge-order bug (picking the NEWEST
    // undone checkpoint's prior value instead of the OLDEST) couldn't show up in any of them. This
    // test re-votes the SAME action and re-delegates the SAME staker on every one of three
    // consecutive (all to-be-undone) blocks, so #28's rollbackTo merge — newest→oldest, oldest wins —
    // has real ambiguity to resolve correctly.
    int k = 20;
    GovernanceTracker t = new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY, k);

    byte[] proposal = proposalBody();
    byte[] proposalTxId = ConwayTx.txId(proposal);
    byte[] voterHash = filled(28, 0x5A);
    byte[] staker = filled(28, 0x5B);

    t.applyTxBody(proposal); // tables the action; the rollback target below has no votes/delegation
    t.commitCheckpoint(point(10));

    t.applyTxBody(voteBody(proposalTxId, 0, voterHash, 0)); // NO
    t.applyTxBody(delegationBody(staker, filled(28, 0xD1)));
    t.commitCheckpoint(point(20));

    t.applyTxBody(voteBody(proposalTxId, 0, voterHash, 1)); // YES — re-votes the SAME action/voter
    t.applyTxBody(delegationBody(staker, filled(28, 0xD2))); // re-delegates the SAME staker
    t.commitCheckpoint(point(30));

    t.applyTxBody(voteBody(proposalTxId, 0, voterHash, 2)); // ABSTAIN — re-votes again
    t.applyTxBody(delegationBody(staker, filled(28, 0xD3))); // re-delegates again
    t.commitCheckpoint(point(40));

    // Undoes @20, @30, @40 — all three touch the same (action,voter) and the same staker. Correct:
    // exactly as if none of them ever happened (no vote, no delegation), since @10 predates all of
    // them. A newest-wins merge bug would instead surface the @20 (or @30) intermediate value.
    t.rollbackTo(point(10));

    Governance.GovActionId id = new Governance.GovActionId(proposalTxId, 0);
    assertTrue(t.govState().votesFor(id).isEmpty(), "the action has no votes as of @10");
    assertTrue(
        t.delegationState().delegationOf(Credential.keyHash(staker)).isEmpty(),
        "the staker is undelegated as of @10");
  }
}
