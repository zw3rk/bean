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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRetirement;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * #6379 (cardano-node 11.3.0 / {@link LeiosPrototype#W51A}): Dijkstra's POOLREAP removes the votes
 * of every stake pool retiring at the epoch boundary from all governance proposals ({@code
 * gasStakePoolVotes} without the retiring pool ids). A retiring pool's vote is present before its
 * retirement epoch and pruned at it; an active pool's vote and every DRep vote stay; a pool that
 * re-registers later gets no vote back, because the vote itself is gone — not merely inert while
 * the pool has no voting stake. Below W51A (the rc-2026w51 pin, and Conway's POOLREAP in every pin)
 * no cleanup runs and the vote stays tabled.
 *
 * <p>The boundary half is exercised end to end over a hand-built {@link LedgerState}: pools
 * registered and one scheduled to retire entering epoch 301, ticked under an explicit generation
 * the way the Dijkstra epoch rule ticks, with the fold consuming {@link
 * LedgerState#lastReapedPoolIds()} exactly as the production boundary wiring does (gated on {@link
 * LeiosPrototype#cleansRetiredStakePoolVotesAtBoundary()}).
 */
final class RetiredPoolVoteCleanupW51aTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static final byte[] DYING = filled(28, 0xE1);
  private static final byte[] LIVE = filled(28, 0xE2);
  private static final String DYING_HEX = HexFormat.of().formatHex(DYING);

  private static final GovActionId ACTION = new GovActionId(filled(32, 0x01), 0);
  private static final Voter DYING_VOTER = new Voter(Role.POOL_KEY, DYING);
  private static final Voter LIVE_VOTER = new Voter(Role.POOL_KEY, LIVE);
  private static final Voter DREP_VOTER = new Voter(Role.DREP_KEY, filled(28, 0xD9));

  /** Two pools registered at epoch 300, DYING scheduled to retire entering 301. */
  private static LedgerState stateAt300(LeiosPrototype prototype) {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(prototype);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0xA1)),
            List.of(),
            List.of(
                new PoolRegistration(
                    DYING,
                    filled(32, 0xEB),
                    new PoolParameters(
                        1_000L, 340L, Ratio.of(1, 50), key(0x96), List.of(key(0x77)))),
                new PoolRegistration(
                    LIVE,
                    filled(32, 0xEA),
                    new PoolParameters(
                        1_000L, 340L, Ratio.of(1, 50), key(0x95), List.of(key(0x77))))),
            List.of()));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300L);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(), List.of(), List.of(), List.of(), List.of(new PoolRetirement(DYING, 301L))));
    return s;
  }

  /** One tabled action carrying each pool's vote and a DRep's. */
  private static GovState govState() {
    ProposalProcedure info =
        new ProposalProcedure(1L, new byte[29], new GovAction.InfoAction(), Optional.empty());
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(ACTION, info);
    return GovState.seeded(
        tabled,
        Map.of(
            ACTION, Map.of(DYING_VOTER, Vote.YES, LIVE_VOTER, Vote.NO, DREP_VOTER, Vote.ABSTAIN)));
  }

  /** The production fold's consumption of a boundary, as {@code complete()} / the tracker do it. */
  private static GovState foldBoundary(GovState gov, LedgerState ledger) {
    if (!ledger.leiosPrototype().cleansRetiredStakePoolVotesAtBoundary()) {
      return gov;
    }
    List<byte[]> reaped =
        ledger.lastReapedPoolIds().stream().map(HexFormat.of()::parseHex).toList();
    return gov.withoutStakePoolVotes(reaped);
  }

  /**
   * (+) W51A: the retiring pool's vote is present before the boundary, the tick into its retirement
   * epoch reaps it, and the fold's prune removes exactly its vote — the active pool's and the
   * DRep's stay.
   */
  @Test
  void w51aPrunesTheRetiringPoolsVoteAtItsRetirementBoundary() {
    LedgerState ledger = stateAt300(LeiosPrototype.W51A);
    GovState gov = govState();
    assertEquals(Vote.YES, gov.votesFor(ACTION).get(DYING_VOTER), "present before the boundary");
    assertTrue(ledger.isPoolRegistered(DYING_HEX));

    ledger.tickEpoch(); // 300 -> 301: Dijkstra POOLREAP reaps DYING

    assertFalse(ledger.isPoolRegistered(DYING_HEX), "reaped at its retirement epoch");
    assertEquals(Set.of(DYING_HEX), ledger.lastReapedPoolIds());
    GovState after = foldBoundary(gov, ledger);
    assertFalse(after.votesFor(ACTION).containsKey(DYING_VOTER), "pruned at the boundary");
    assertEquals(Vote.NO, after.votesFor(ACTION).get(LIVE_VOTER), "the active pool keeps its vote");
    assertEquals(Vote.ABSTAIN, after.votesFor(ACTION).get(DREP_VOTER), "DRep votes are untouched");
    assertEquals(Set.of(ACTION), gov.actionsWithStakePoolVotes(List.of(DYING)));
  }

  /** (−) W51 (the rc-2026w51 pin): the pool still reaps, but its vote stays tabled. */
  @Test
  void w51KeepsTheRetiringPoolsVote() {
    LedgerState ledger = stateAt300(LeiosPrototype.W51);
    GovState gov = govState();

    ledger.tickEpoch(); // 300 -> 301

    assertFalse(ledger.isPoolRegistered(DYING_HEX), "POOLREAP itself is unchanged");
    GovState after = foldBoundary(gov, ledger);
    assertEquals(Vote.YES, after.votesFor(ACTION).get(DYING_VOTER), "no #6379 cleanup below W51A");
  }

  /** (−) The prune names only the retiring pool: live and unknown pools change nothing. */
  @Test
  void onlyTheRetiringPoolsVoteIsRemoved() {
    GovState gov = govState();
    GovState after = gov.withoutStakePoolVotes(List.of(LIVE));
    assertEquals(Vote.YES, after.votesFor(ACTION).get(DYING_VOTER));
    assertFalse(after.votesFor(ACTION).containsKey(LIVE_VOTER));
    assertEquals(gov.votesFor(ACTION), gov.withoutStakePoolVotes(List.of()).votesFor(ACTION));
    assertEquals(
        gov.votesFor(ACTION),
        gov.withoutStakePoolVotes(List.of(filled(28, 0x42))).votesFor(ACTION),
        "a pool that never voted changes nothing");
    assertTrue(
        GovState.EMPTY.withoutStakePoolVotes(List.of(DYING)).votesFor(ACTION).isEmpty(),
        "an empty state stays empty");
  }
}
