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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.math.BigInteger;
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

  /** PV 10 with SPO hard-fork threshold 1/2 and every DRep threshold 0 (31-field array). */
  private static byte[] pparamsSpoThresholdHalf() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
      } else if (i == 22) {
        w.writeArrayHeader(5);
        for (int k = 0; k < 5; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(k == 3 ? 1 : 0).writeUInt(k == 3 ? 2 : 1);
        }
      } else if (i == 23) {
        w.writeArrayHeader(10);
        for (int k = 0; k < 10; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(0).writeUInt(1);
        }
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  /**
   * (+) First-boundary fallback ordering (senior-review P1 #6): when no frozen proposal set exists
   * for {@code epoch - 1}, {@code runEnactment} tallies the live tracker — so the drop must land
   * AFTER it: DYING's vote (the only SPO yes, threshold 1/2, all its stake) still enacts the
   * HardForkInitiation for epoch 301, while DYING's vote on the other action is excluded from the
   * post-boundary (frozen) state.
   */
  @Test
  void theFirstBoundaryFallbackStillCountsTheRetiringPoolsVoteForEnactment() {
    // HF action (DYING yes) + a second InfoAction also carrying DYING's vote.
    Governance.GovActionId hf = ACTION;
    Governance.GovActionId other = new Governance.GovActionId(filled(32, 0x02), 0);
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE1;
    System.arraycopy(filled(28, 0xA1), 0, rewardAccount, 1, 28);
    Map<Governance.GovActionId, Governance.ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(
        hf,
        new Governance.ProposalProcedure(
            100_000L,
            rewardAccount,
            new Governance.GovAction.HardForkInitiation(
                Optional.empty(), new Governance.ProtocolVersion(11L, BigInteger.ZERO)),
            Optional.empty()));
    tabled.put(
        other,
        new Governance.ProposalProcedure(
            100_000L, rewardAccount, new Governance.GovAction.InfoAction(), Optional.empty()));
    GovState gov =
        GovState.seeded(
            tabled,
            Map.of(
                hf, Map.of(DYING_VOTER, Governance.Vote.YES),
                other, Map.of(DYING_VOTER, Governance.Vote.YES)));
    GovernanceTracker tracker = new GovernanceTracker(gov, VoteDelegationState.EMPTY);

    LedgerState state = state(LeiosPrototype.W51A);
    // The replay's expiry input reads the ledger's tracked deposits: seed both proposals with a
    // far-future expiry, or the seeded tracker entries would read as expired at epoch 0.
    state.seedProposalDeposits(tabled, Map.of(hf, 330L, other, 330L));
    // DYING holds all the set-snapshot stake (one staker delegated to it), in every mark.
    StakeSnapshot staked =
        new StakeSnapshot(
            Map.of(key(0xA1), 1_000L),
            Map.of(key(0xA1), DYING),
            Map.of(DYING_HEX, filled(32, 0xEB)));
    state.seedSnapshots(staked, staked, staked, 300L);

    GenesisStakingReplay replay =
        new GenesisStakingReplay(state, tracker, EpochSchedule.fromGenesis(EPOCH_LENGTH));
    replay.enableRatify(pparamsSpoThresholdHalf(), Map.of(), Ratio.ZERO, 30L, 0L);

    replay.advanceEpochTo(301L * EPOCH_LENGTH);

    assertEquals(301L, state.currentEpoch());
    assertFalse(state.isPoolRegistered(DYING_HEX), "POOLREAP reaped DYING at 301");
    assertTrue(
        replay.lastCandidate() != null && replay.lastCandidate().enactedIds().contains(hf),
        "the fallback tally still counts DYING's vote for epoch 301's enactment: "
            + (replay.lastCandidate() == null ? null : replay.lastCandidate().enactedIds()));
    assertFalse(
        tracker.govState().votesFor(other).containsKey(DYING_VOTER),
        "and the vote is excluded from the post-boundary frozen state");
    assertTrue(
        tracker.govState().tabledProposals().containsKey(other),
        "the unenacted action stays tabled, minus the retired pool's vote");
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

  /** transaction_body {0: [], 1: [], 2: 0, 19: {[4, poolHash]: {ACTION: [yes, nil]}}} — a pool vote. */
  private static byte[] poolYesVoteBody(byte[] poolHash) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(19)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(4) // POOL_KEY
        .writeBytes(poolHash)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeBytes(ACTION.txId())
        .writeUInt(ACTION.index())
        .writeArrayHeader(2)
        .writeUInt(1) // YES
        .writeNull()
        .toByteArray();
  }

  /**
   * Senior-review P0 #1 (round 2): the crossing block itself carries governance. The pre-block
   * retired-pool drop must not seal a synthetic zero-hash checkpoint at the crossing slot (that
   * collided with the real block's point and threw), the retired pool's prior vote is dropped,
   * and the crossing block's own vote (LIVE flips NO→YES) is folded at the real point.
   */
  @Test
  void theCrossingBlockItselfFoldsItsGovernanceAfterThePreBlockDrop() {
    LedgerState state = state(LeiosPrototype.W51A);
    GovernanceTracker tracker = tracker();
    GenesisStakingReplay replay =
        new GenesisStakingReplay(state, tracker, EpochSchedule.fromGenesis(EPOCH_LENGTH));

    long slot = 301L * EPOCH_LENGTH;
    LedgerPoint point = new LedgerPoint(slot, filled(32, 0xB1));
    byte[] crossingBlock =
        DijkstraSubTxWire.dijkstraRankingBlock(slot, List.of(poolYesVoteBody(LIVE)));

    assertDoesNotThrow(() -> replay.applyBlock(point, crossingBlock));

    assertEquals(301L, state.currentEpoch());
    assertFalse(state.isPoolRegistered(DYING_HEX), "POOLREAP reaped the pool");
    Map<Governance.Voter, Governance.Vote> votes = tracker.govState().votesFor(ACTION);
    assertFalse(votes.containsKey(DYING_VOTER), "the retired pool's prior vote is dropped");
    assertEquals(
        Governance.Vote.YES,
        votes.get(LIVE_VOTER),
        "the crossing block's own vote folded (seeded NO, cast YES in the block)");
    GovState atPoint = tracker.govStateAt(point).orElseThrow();
    assertEquals(Governance.Vote.YES, atPoint.votesFor(ACTION).get(LIVE_VOTER));
    assertFalse(atPoint.votesFor(ACTION).containsKey(DYING_VOTER));
  }
}
