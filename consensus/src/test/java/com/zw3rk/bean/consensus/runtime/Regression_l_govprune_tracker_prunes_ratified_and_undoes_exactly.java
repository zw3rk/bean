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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>L-GOVPRUNE</b>, the tracker half: the live {@link GovState} must lose what an
 * epoch boundary removes, and a reorg below that boundary must put every removed proposal back —
 * content, votes and <em>position</em> (RATIFY breaks priority ties by tabling order).
 */
final class Regression_l_govprune_tracker_prunes_ratified_and_undoes_exactly {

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

  private static ProposalProcedure info() {
    return new ProposalProcedure(100L, new byte[29], new GovAction.InfoAction(), Optional.empty());
  }

  private static ProposalProcedure withdrawal() {
    return new ProposalProcedure(
        100L, new byte[29], new GovAction.TreasuryWithdrawals(List.of(), 5L), Optional.empty());
  }

  private static final GovActionId X = id(0x01);
  private static final GovActionId Y = id(0x02); // the enacted TreasuryWithdrawals
  private static final GovActionId Z = id(0x03);
  private static final Voter DREP = new Voter(Role.DREP_KEY, filled(28, 0xD1));

  private static GovernanceTracker tracker() {
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(X, info());
    tabled.put(Y, withdrawal());
    tabled.put(Z, info());
    GovState seed = GovState.seeded(tabled, Map.of(Y, Map.of(DREP, Vote.YES)));
    GovernanceTracker t = new GovernanceTracker(seed, VoteDelegationState.EMPTY);
    t.commitCheckpoint(point(10)); // the last block of the old epoch
    t.commitCheckpoint(point(20)); // the first block of the new epoch: the boundary fires here
    return t;
  }

  @Test
  void anEnactedActionLeavesTheTabledSet() {
    GovernanceTracker t = tracker();
    Set<GovActionId> removed = t.pruneRatified(point(20), List.of(Y), List.of());
    assertEquals(Set.of(Y), removed);
    assertEquals(List.of(X, Z), List.copyOf(t.govState().tabledProposals().keySet()));
    assertTrue(t.govState().votesFor(Y).isEmpty(), "its votes go with it");
  }

  @Test
  void anExpiredActionLeavesTheTabledSet() {
    GovernanceTracker t = tracker();
    t.pruneRatified(point(20), List.of(), List.of(X));
    assertEquals(List.of(Y, Z), List.copyOf(t.govState().tabledProposals().keySet()));
  }

  @Test
  void aRollbackBelowTheBoundaryRestoresContentVotesAndPosition() {
    GovernanceTracker t = tracker();
    t.pruneRatified(point(20), List.of(Y), List.of(X));
    t.rollbackTo(point(10));
    assertEquals(
        List.of(X, Y, Z),
        List.copyOf(t.govState().tabledProposals().keySet()),
        "restored at their ORIGINAL positions, not re-appended");
    assertEquals(Map.of(DREP, Vote.YES), t.govState().votesFor(Y), "votes restored");
  }

  @Test
  void aRollbackToTheBoundaryBlockKeepsThePrune() {
    GovernanceTracker t = tracker();
    t.pruneRatified(point(20), List.of(Y), List.of());
    t.rollbackTo(point(20));
    assertEquals(List.of(X, Z), List.copyOf(t.govState().tabledProposals().keySet()));
  }

  @Test
  void aStaleBoundaryIsRefused() {
    GovernanceTracker t = tracker();
    assertTrue(
        t.pruneRatified(point(10), List.of(Y), List.of()).isEmpty(),
        "a point the tracker is already past cannot be pruned precisely, so nothing is removed");
    assertEquals(List.of(X, Y, Z), List.copyOf(t.govState().tabledProposals().keySet()));
  }
}
