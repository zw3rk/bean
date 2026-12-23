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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Senior-review P0 #1/#3 (#6379): {@link GovernanceTracker#dropRetiredStakePoolVotes} is
 * point-aware like {@code pruneRatified} / {@code pruneCommitteeHotKeys} — its undo seals in the
 * crossing block's ({@code B}) checkpoint, the crossing block's own post-tick pool votes stand,
 * and the prune is recorded in (and replayed from) the {@link RatifyDecisionLog} so a settled
 * tracker reaches the same state.
 */
final class Regression_w51a_retired_pool_votes_tracker {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static GovActionId id(int b) {
    return new GovActionId(filled(32, b), 0);
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  private static final byte[] DYING = filled(28, 0xE1);
  private static final byte[] LIVE = filled(28, 0xE2);
  private static final GovActionId X = id(0x01);
  private static final GovActionId Y = id(0x02);
  private static final Voter DYING_VOTER = new Voter(Role.POOL_KEY, DYING);
  private static final Voter LIVE_VOTER = new Voter(Role.POOL_KEY, LIVE);

  private static ProposalProcedure info() {
    return new ProposalProcedure(100L, new byte[29], new GovAction.InfoAction(), Optional.empty());
  }

  /** A tracker seeded with X (DYING yes, LIVE no) and Y (DYING yes), committed at slots 10/20. */
  private static GovernanceTracker tracker() {
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(X, info());
    tabled.put(Y, info());
    GovState seed =
        GovState.seeded(
            tabled,
            Map.of(
                X, Map.of(DYING_VOTER, Vote.YES, LIVE_VOTER, Vote.NO),
                Y, Map.of(DYING_VOTER, Vote.YES)));
    GovernanceTracker t = new GovernanceTracker(seed, VoteDelegationState.EMPTY);
    t.commitCheckpoint(point(10)); // last block of the old epoch
    t.commitCheckpoint(point(20)); // B: the crossing block, just folded and committed
    return t;
  }

  /** transaction_body {0: [], 19: {[4, poolHash]: {[txId, idx]: [yes, nil]}}} — a pool vote. */
  private static byte[] poolVoteBody(GovActionId action, byte[] poolHash, int voteValue) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(19)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(4) // POOL_KEY
        .writeBytes(poolHash)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeBytes(action.txId())
        .writeUInt(action.index())
        .writeArrayHeader(2)
        .writeUInt(voteValue)
        .writeNull()
        .toByteArray();
  }

  @Test
  void intraEpochRollbackToTheBoundaryBlockDoesNotResurrectTheRetiredVote() {
    GovernanceTracker t = tracker();
    t.dropRetiredStakePoolVotes(point(20), List.of(DYING));
    assertFalse(t.govState().votesFor(X).containsKey(DYING_VOTER), "pruned at the boundary");
    t.commitCheckpoint(point(30)); // B+1 seals AFTER the prune
    t.rollbackTo(point(20)); // intra-epoch rollback B+1 -> B
    assertFalse(
        t.govState().votesFor(X).containsKey(DYING_VOTER),
        "the prune sealed in B's checkpoint, so rolling back to B keeps it (no resurrection)");
    assertEquals(Vote.NO, t.govState().votesFor(X).get(LIVE_VOTER), "the live pool keeps its vote");
  }

  @Test
  void rollbackAcrossTheBoundaryRestoresTheRetiredVote() {
    GovernanceTracker t = tracker();
    t.dropRetiredStakePoolVotes(point(20), List.of(DYING));
    t.commitCheckpoint(point(30));
    t.rollbackTo(point(10)); // across the boundary B -> B-1
    assertEquals(
        Vote.YES,
        t.govState().votesFor(X).get(DYING_VOTER),
        "the retired pool's vote is back in the old epoch");
    assertEquals(Vote.YES, t.govState().votesFor(Y).get(DYING_VOTER));
  }

  @Test
  void aFreshVoteCastInTheCrossingBlockItselfSurvives() {
    // Y carries DYING's OLD vote (seeded); X gets DYING's FRESH vote from B's own transactions
    // (folded post-tick, before the commit — upstream POOLREAP precedes BBODY, so a pool that
    // re-registered in B voted legally).
    // tracker() committed checkpoints at 10 and 20; roll back to 10 and fold the crossing
    // block B (slot 20) afresh, with DYING's vote inside it, post-tick.
    GovernanceTracker fresh = tracker();
    fresh.rollbackTo(point(10));
    fresh.applyTxBody(poolVoteBody(X, DYING, 0)); // NO: overwrites the seeded YES
    fresh.commitCheckpoint(point(20));
    fresh.dropRetiredStakePoolVotes(point(20), List.of(DYING));

    assertEquals(
        Vote.NO,
        fresh.govState().votesFor(X).get(DYING_VOTER),
        "the vote cast in the crossing block itself (NO, overwriting the seeded YES) survives");
    assertFalse(
        fresh.govState().votesFor(Y).containsKey(DYING_VOTER),
        "the pool's older vote on another action is still pruned (per-action exemption)");
    assertEquals(Vote.NO, fresh.govState().votesFor(X).get(LIVE_VOTER));
    // And the exemption is exactly what B's undo restores around: back below B, X has DYING's
    // seeded vote and Y its seeded vote again.
    fresh.rollbackTo(point(10));
    assertEquals(Vote.YES, fresh.govState().votesFor(X).get(DYING_VOTER));
    assertEquals(Vote.YES, fresh.govState().votesFor(Y).get(DYING_VOTER));
  }

  @Test
  void aStaleBoundaryPointIsRefused() {
    GovernanceTracker t = tracker();
    t.dropRetiredStakePoolVotes(point(10), List.of(DYING));
    assertEquals(
        Vote.YES,
        t.govState().votesFor(X).get(DYING_VOTER),
        "a point the tracker is already past cannot be pruned precisely, so nothing is removed");
  }

  /** [0, 0]: an unrecognised era arm — BlockView's skip sentinel, decodable and unparsed. */
  private static final byte[] unparsedBlock =
      new CborWriter().writeArrayHeader(2).writeUInt(0).writeUInt(0).toByteArray();

  @Test
  void thePruneReplaysIntoASettledTrackerThroughTheDecisionLog() {
    RatifyDecisionLog log = new RatifyDecisionLog();
    GovernanceTracker live = tracker();
    live.recordDecisionsInto(log);
    // The live composite: governance folds B (here: commits its checkpoint), then the boundary
    // wiring drops the retired pool's votes at B — all inside the bracketed block.
    BlockSink sink =
        new BlockSink() {
          @Override
          public void applyBlock(LedgerPoint point, byte[] rawBlock) {
            live.dropRetiredStakePoolVotes(point, List.of(DYING));
          }

          @Override
          public void rollbackTo(LedgerPoint point) {}
        };
    log.bracket(sink).applyBlock(point(20), unparsedBlock);
    assertFalse(live.govState().votesFor(X).containsKey(DYING_VOTER), "live: pruned");
    assertTrue(log.taint().isEmpty(), () -> String.valueOf(log.taint()));

    GovernanceTracker settled = tracker();
    LedgerStateTracker settledSigma =
        new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"));
    assertTrue(
        log.foldSettled(point(20), unparsedBlock, settledSigma, settled),
        "the settled fold consumed the block and its decisions");
    assertFalse(
        settled.govState().votesFor(X).containsKey(DYING_VOTER),
        "settled: the retired-pool prune replayed, so a TRUST resume cannot resurrect the vote");
    assertEquals(Vote.NO, settled.govState().votesFor(X).get(LIVE_VOTER));
    assertEquals(live.govState().votesFor(X), settled.govState().votesFor(X));
  }
}
