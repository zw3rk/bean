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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * #6379 on the genesis-replay boundary path: {@link GenesisStakingReplay#advanceEpochTo} ticks the
 * ledger (its POOLREAP reaps the retiring pool and, under {@code W51A}, records it), and the replay
 * must then drop that pool's stake-pool votes from the live {@link GovernanceTracker} — before the
 * post-boundary {@code frozenProposals} snapshot the next boundary ratifies by. The production twin
 * is {@code GovernanceBoot}'s boundary wiring; this pins the replay twin.
 *
 * <p>Under W51 (the rc-2026w51 pin) the pool still reaps but its vote stays tabled.
 */
final class Regression_w51a_replay_drops_retired_pool_votes {

  private static final long EPOCH_LENGTH = 21_600L;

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
  private static final Governance.GovActionId ACTION =
      new Governance.GovActionId(filled(32, 0x01), 0);
  private static final Governance.Voter DYING_VOTER =
      new Governance.Voter(Governance.Role.POOL_KEY, DYING);
  private static final Governance.Voter LIVE_VOTER =
      new Governance.Voter(Governance.Role.POOL_KEY, LIVE);
  private static final Governance.Voter DREP_VOTER =
      new Governance.Voter(Governance.Role.DREP_KEY, filled(28, 0xD9));

  /**
   * A ledger at epoch 300 with DYING registered and retiring entering 301, under {@code prototype}.
   */
  private static LedgerState state(LeiosPrototype prototype) {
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
                        1_000L, 340L, Ratio.of(1, 50), key(0x96), List.of(key(0x77))))),
            List.of()));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300L);
    s.seedPendingRetirements(Map.of(DYING_HEX, 301L));
    return s;
  }

  /** A tracker seeded with one tabled action carrying each pool's vote and a DRep's. */
  private static GovernanceTracker tracker() {
    Governance.ProposalProcedure info =
        new Governance.ProposalProcedure(
            1L, new byte[29], new Governance.GovAction.InfoAction(), Optional.empty());
    Map<Governance.GovActionId, Governance.ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(ACTION, info);
    GovState gov =
        GovState.seeded(
            tabled,
            Map.of(
                ACTION,
                Map.of(
                    DYING_VOTER,
                    Governance.Vote.YES,
                    LIVE_VOTER,
                    Governance.Vote.NO,
                    DREP_VOTER,
                    Governance.Vote.ABSTAIN)));
    return new GovernanceTracker(gov, VoteDelegationState.EMPTY);
  }

  /**
   * (+) W51A: crossing into the retirement epoch prunes DYING's vote; LIVE's and the DRep's stay.
   */
  @Test
  void w51aReplayDropsTheRetiredPoolsVoteAtTheBoundary() {
    LedgerState state = state(LeiosPrototype.W51A);
    GovernanceTracker tracker = tracker();
    GenesisStakingReplay replay =
        new GenesisStakingReplay(state, tracker, EpochSchedule.fromGenesis(EPOCH_LENGTH));
    assertEquals(Governance.Vote.YES, tracker.govState().votesFor(ACTION).get(DYING_VOTER));

    replay.advanceEpochTo(301L * EPOCH_LENGTH);

    assertEquals(301L, state.currentEpoch());
    assertFalse(state.isPoolRegistered(DYING_HEX), "POOLREAP reaped the pool");
    Map<Governance.Voter, Governance.Vote> votes = tracker.govState().votesFor(ACTION);
    assertFalse(votes.containsKey(DYING_VOTER), "its vote is pruned at the boundary (#6379)");
    assertEquals(Governance.Vote.NO, votes.get(LIVE_VOTER), "the active pool keeps its vote");
    assertEquals(Governance.Vote.ABSTAIN, votes.get(DREP_VOTER), "DRep votes are untouched");
  }

  /**
   * (−) W51: the pool reaps at the same boundary but its vote stays tabled (the rc-2026w51 pin).
   */
  @Test
  void w51ReplayKeepsTheRetiredPoolsVote() {
    LedgerState state = state(LeiosPrototype.W51);
    GovernanceTracker tracker = tracker();
    GenesisStakingReplay replay =
        new GenesisStakingReplay(state, tracker, EpochSchedule.fromGenesis(EPOCH_LENGTH));

    replay.advanceEpochTo(301L * EPOCH_LENGTH);

    assertEquals(301L, state.currentEpoch());
    assertFalse(state.isPoolRegistered(DYING_HEX));
    assertEquals(
        Governance.Vote.YES,
        tracker.govState().votesFor(ACTION).get(DYING_VOTER),
        "no #6379 cleanup below W51A");
    assertTrue(tracker.govState().votesFor(ACTION).containsKey(LIVE_VOTER));
  }
}
