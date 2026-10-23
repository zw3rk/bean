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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingGovernanceState.Boundary;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CommitteeMemberView;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.CommitteeColdResigned;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.CommitteeHotAuthorized;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Events;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * LED8-1: hot-key authorizations and cold-key resignations for committee credentials that are not
 * currently seated are held pending — authorized or resigned ahead of the {@code UpdateCommittee}
 * that seats them — instead of being dropped.
 *
 * <p>Before, an authorization (or resignation) event for a cold key outside {@code
 * committeeMembers} was ignored, and a snapshot authorization for such a cold was dropped, so the
 * member started unauthorized (or unresigned) when the seating boundary enacted it, and its later
 * votes no longer counted. Now the authorization pends: the seating {@code UpdateCommittee} applies
 * it, and the checkpoint carries it as a 16th element only while one pends (an empty pending keeps
 * the exact 15-element {@code FORMAT_VERSION = 4} array).
 */
final class Regression_led8_1_pending_committee_member_auth_and_resign {

  private static final byte[] POOL = bytes(28, 0x61);
  private static final byte[] VRF = bytes(32, 0x62);
  private static final Credential STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final Credential DREP = Credential.keyHash(bytes(28, 0x72));
  private static final Credential COLD = Credential.keyHash(bytes(28, 0x73));
  private static final Credential HOT = Credential.keyHash(bytes(28, 0x74));
  private static final Credential COLD_2 = Credential.keyHash(bytes(28, 0x75));
  private static final Credential HOT_2 = Credential.keyHash(bytes(28, 0x76));
  private static final Credential ORPHAN = Credential.keyHash(bytes(28, 0x77));
  private static final Credential ORPHAN_HOT = Credential.keyHash(bytes(28, 0x78));

  /**
   * (+) an authorization for a seated member applies immediately and the checkpoint stays exactly
   * 15 elements. Passes before and after the fix.
   */
  @Test
  void seatedAuthorizationAppliesImmediatelyAndCheckpointStaysFifteen() {
    LedgerAccountingGovernanceState state =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot(GovState.EMPTY, Map.of(), Map.of(COLD, 20L)),
            VoteDelegationState.EMPTY,
            Map.of(COLD, Optional.of(HOT)),
            5L);

    assertEquals(
        neutral(HOT), state.committee().orElseThrow().members().getFirst().hot().orElseThrow());
    assertEquals(15, topLevelArity(state.encode()), "no pending: the 15-element array");
    assertArrayEquals(
        state.encode(),
        LedgerAccountingGovernanceState.decode(state.encode()).encode(),
        "round-trips");
  }

  /**
   * (-) a snapshot authorization for a cold the committee does not seat is held pending: the
   * checkpoint grows to 16 elements. Before the fix the authorization was dropped and the
   * checkpoint stayed 15 elements, so this fails there and passes here.
   */
  @Test
  void snapshotAuthorizationForAnUnseatedColdIsHeldPending() {
    LedgerAccountingGovernanceState state =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot(GovState.EMPTY, Map.of(), Map.of(COLD, 20L)),
            VoteDelegationState.EMPTY,
            Map.of(COLD_2, Optional.of(HOT_2)),
            5L);

    assertEquals(16, topLevelArity(state.encode()), "one pending authorization: 16 elements");
    LedgerAccountingGovernanceState restored =
        LedgerAccountingGovernanceState.decode(state.encode());
    assertArrayEquals(state.encode(), restored.encode(), "the pending authorization round-trips");
    assertEquals(
        16, topLevelArity(restored.encode()), "re-encoding keeps the pending authorization");
  }

  /**
   * (-) a snapshot resignation for a cold the committee does not seat is held pending as an empty
   * authorization. Before the fix it was dropped, so this fails there and passes here.
   */
  @Test
  void snapshotResignationForAnUnseatedColdIsHeldPending() {
    LedgerAccountingGovernanceState state =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot(GovState.EMPTY, Map.of(), Map.of(COLD, 20L)),
            VoteDelegationState.EMPTY,
            Map.of(COLD_2, Optional.empty()),
            5L);

    assertEquals(16, topLevelArity(state.encode()), "one pending resignation: 16 elements");
    assertArrayEquals(
        state.encode(),
        LedgerAccountingGovernanceState.decode(state.encode()).encode(),
        "the pending resignation round-trips");
  }

  /**
   * (-) the seating {@code UpdateCommittee} applies the pended hot key. Before the fix the member
   * was seated unauthorized, so the hot-key assertion fails there and passes here; the consumed
   * pending is gone, so the checkpoint is 15 elements again.
   */
  @Test
  void enactedUpdateCommitteeSeatsThePendingColdWithItsHotKey() {
    GovActionId updateId = action(0x40, 0);
    GovAction.UpdateCommittee update =
        new GovAction.UpdateCommittee(
            Optional.empty(),
            List.of(),
            List.of(new Governance.CommitteeMember(COLD_2, 30L)),
            new Governance.UnitInterval(BigInteger.ONE, BigInteger.valueOf(2L)));
    DRep credentialed = new DRep.Credentialed(DREP);
    LedgerAccountingGovernanceState before =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot(
                GovState.seeded(
                    Map.of(updateId, proposal(update, 5L)), Map.of(updateId, allYesVotes())),
                Map.of(updateId, 10L),
                Map.of(COLD, 20L)),
            VoteDelegationState.restore(Map.of(STAKER, credentialed), Set.of(DREP)),
            // COLD authorizes its hot key at once; COLD_2 authorizes ahead of being seated.
            Map.of(COLD, Optional.of(HOT), COLD_2, Optional.of(HOT_2)),
            0L);
    LedgerState ledger = ledgerAt(0L);
    ledger.seedProposalDeposits(
        Map.of(updateId, before.govState().proposal(updateId).orElseThrow()),
        Map.of(updateId, 10L));

    Boundary updateBoundary = before.enact(ledger, protocol(), 1L, false);

    assertEquals(List.of(updateId), updateBoundary.enacted());
    CommitteeMemberView seated = member(updateBoundary.state(), COLD_2);
    assertEquals(
        neutral(HOT_2),
        seated.hot().orElseThrow(),
        "the seating boundary applies the pended hot key");
    assertEquals(15, topLevelArity(updateBoundary.state().encode()), "the pending is consumed");
    assertArrayEquals(
        updateBoundary.state().encode(),
        LedgerAccountingGovernanceState.decode(updateBoundary.state().encode()).encode());
  }

  /**
   * (-) the seating {@code UpdateCommittee} applies the pended resignation. Before the fix the
   * member was seated unresigned, so this fails there and passes here.
   */
  @Test
  void enactedUpdateCommitteeSeatsThePendingResignation() {
    GovActionId updateId = action(0x41, 0);
    GovAction.UpdateCommittee update =
        new GovAction.UpdateCommittee(
            Optional.empty(),
            List.of(),
            List.of(new Governance.CommitteeMember(COLD_2, 30L)),
            new Governance.UnitInterval(BigInteger.ONE, BigInteger.valueOf(2L)));
    DRep credentialed = new DRep.Credentialed(DREP);
    LedgerAccountingGovernanceState before =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot(
                GovState.seeded(
                    Map.of(updateId, proposal(update, 5L)), Map.of(updateId, allYesVotes())),
                Map.of(updateId, 10L),
                Map.of(COLD, 20L)),
            VoteDelegationState.restore(Map.of(STAKER, credentialed), Set.of(DREP)),
            Map.of(COLD, Optional.of(HOT), COLD_2, Optional.empty()),
            0L);
    LedgerState ledger = ledgerAt(0L);
    ledger.seedProposalDeposits(
        Map.of(updateId, before.govState().proposal(updateId).orElseThrow()),
        Map.of(updateId, 10L));

    Boundary updateBoundary = before.enact(ledger, protocol(), 1L, false);

    assertEquals(List.of(updateId), updateBoundary.enacted());
    assertTrue(
        member(updateBoundary.state(), COLD_2).resigned(),
        "the seating boundary applies the pended resignation");
  }

  /**
   * (+) a pending authorization that can never be seated — its cold is neither seated nor proposed
   * — is dropped at the boundary. Passes before and after the fix.
   */
  @Test
  void orphanedPendingIsDroppedAtTheBoundary() {
    GovActionId updateId = action(0x42, 0);
    GovAction.UpdateCommittee update =
        new GovAction.UpdateCommittee(
            Optional.empty(),
            List.of(),
            List.of(new Governance.CommitteeMember(COLD_2, 30L)),
            new Governance.UnitInterval(BigInteger.ONE, BigInteger.valueOf(2L)));
    DRep credentialed = new DRep.Credentialed(DREP);
    LedgerAccountingGovernanceState before =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot(
                GovState.seeded(
                    Map.of(updateId, proposal(update, 5L)), Map.of(updateId, allYesVotes())),
                Map.of(updateId, 10L),
                Map.of(COLD, 20L)),
            VoteDelegationState.restore(Map.of(STAKER, credentialed), Set.of(DREP)),
            Map.of(
                COLD,
                Optional.of(HOT),
                COLD_2,
                Optional.of(HOT_2),
                ORPHAN,
                Optional.of(ORPHAN_HOT)),
            0L);
    assertEquals(16, topLevelArity(before.encode()), "two pending authorizations before enact");
    LedgerState ledger = ledgerAt(0L);
    ledger.seedProposalDeposits(
        Map.of(updateId, before.govState().proposal(updateId).orElseThrow()),
        Map.of(updateId, 10L));

    Boundary updateBoundary = before.enact(ledger, protocol(), 1L, false);

    assertEquals(List.of(updateId), updateBoundary.enacted());
    assertEquals(
        neutral(HOT_2),
        member(updateBoundary.state(), COLD_2).hot().orElseThrow(),
        "the proposed cold keeps its pended hot key");
    assertEquals(15, topLevelArity(updateBoundary.state().encode()), "nothing pends afterwards");
  }

  /**
   * (-) an authorization event for a cold proposed by a tabled (not yet enacted) {@code
   * UpdateCommittee} is held pending. Before the fix the event was ignored, so the 16-element
   * assertion fails there and passes here.
   */
  @Test
  void authorizationEventForAProposedColdIsHeldPending() {
    LedgerAccountingGovernanceState seated =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot(GovState.EMPTY, Map.of(), Map.of(COLD, 20L)),
            VoteDelegationState.EMPTY,
            Map.of(COLD, Optional.of(HOT)),
            5L);
    GovActionId updateId = action(0x43, 0);
    GovAction.UpdateCommittee update =
        new GovAction.UpdateCommittee(
            Optional.empty(),
            List.of(),
            List.of(new Governance.CommitteeMember(COLD_2, 30L)),
            new Governance.UnitInterval(BigInteger.ONE, BigInteger.valueOf(2L)));
    Events authorization =
        new Events(
            List.of(),
            List.of(new CommitteeHotAuthorized(neutral(COLD_2), neutral(HOT_2))),
            List.of(),
            List.of(),
            List.of(),
            List.of());
    LedgerAccountingGovernanceState tabled =
        seated.apply(
            updateId.txId(),
            new Governance.TxGovernance(List.of(proposal(update, 5L)), Map.of()),
            DelegationCerts.TxDelegations.EMPTY,
            authorization,
            5L,
            3L,
            7L);

    assertEquals(
        16, topLevelArity(tabled.encode()), "the proposed cold's authorization pends: 16 elements");
    assertArrayEquals(
        tabled.encode(),
        LedgerAccountingGovernanceState.decode(tabled.encode()).encode(),
        "round-trips");

    // The seated member's own authorization still applies at once, not as pending.
    Events seatedAuth =
        new Events(
            List.of(),
            List.of(new CommitteeHotAuthorized(neutral(COLD), neutral(HOT))),
            List.of(),
            List.of(),
            List.of(),
            List.of());
    LedgerAccountingGovernanceState reauthorized =
        seated.apply(
            bytes(32, 0x44),
            Governance.TxGovernance.EMPTY,
            DelegationCerts.TxDelegations.EMPTY,
            seatedAuth,
            5L,
            3L,
            7L);
    assertEquals(
        neutral(HOT),
        reauthorized.committee().orElseThrow().members().getFirst().hot().orElseThrow());
    assertEquals(15, topLevelArity(reauthorized.encode()), "no pending: the 15-element array");
  }

  /**
   * (-) a resignation event for a cold proposed by a tabled {@code UpdateCommittee} is held
   * pending. Before the fix the event was ignored, so this fails there and passes here.
   */
  @Test
  void resignationEventForAProposedColdIsHeldPending() {
    LedgerAccountingGovernanceState seated =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot(GovState.EMPTY, Map.of(), Map.of(COLD, 20L)),
            VoteDelegationState.EMPTY,
            Map.of(COLD, Optional.of(HOT)),
            5L);
    GovActionId updateId = action(0x45, 0);
    GovAction.UpdateCommittee update =
        new GovAction.UpdateCommittee(
            Optional.empty(),
            List.of(),
            List.of(new Governance.CommitteeMember(COLD_2, 30L)),
            new Governance.UnitInterval(BigInteger.ONE, BigInteger.valueOf(2L)));
    Events resignation =
        new Events(
            List.of(),
            List.of(new CommitteeColdResigned(neutral(COLD_2))),
            List.of(),
            List.of(),
            List.of(),
            List.of());
    LedgerAccountingGovernanceState tabled =
        seated.apply(
            updateId.txId(),
            new Governance.TxGovernance(List.of(proposal(update, 5L)), Map.of()),
            DelegationCerts.TxDelegations.EMPTY,
            resignation,
            5L,
            3L,
            7L);

    assertEquals(
        16, topLevelArity(tabled.encode()), "the proposed cold's resignation pends: 16 elements");
    assertArrayEquals(
        tabled.encode(),
        LedgerAccountingGovernanceState.decode(tabled.encode()).encode(),
        "round-trips");
  }

  // ---- fixtures (mirroring LedgerAccountingGovernanceStateTest) ---------------------------------

  private static CommitteeMemberView member(
      LedgerAccountingGovernanceState state, Credential cold) {
    return state.committee().orElseThrow().members().stream()
        .filter(m -> m.cold().equals(neutral(cold)))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no such committee member: " + cold));
  }

  private static long topLevelArity(byte[] encoded) {
    return new CborReader(MemorySegment.ofArray(encoded)).readArrayHeader();
  }

  private static SnapshotGovState snapshot(
      GovState gov, Map<GovActionId, Long> expiry, Map<Credential, Long> committee) {
    return new SnapshotGovState(
        gov,
        committee,
        Ratio.of(1L, 2L),
        expiry,
        List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
        new DRepStakeDistribution(Map.of(new DRep.Credentialed(DREP), 9L)),
        Map.of(DREP, 20L),
        Map.of(Credential.keyHash(POOL), 9L));
  }

  private static LedgerState ledgerAt(long epoch) {
    LedgerState ledger = new LedgerState();
    StakeSnapshot snapshot = snapshotStake();
    ledger.seedSnapshots(snapshot, snapshot, snapshot, epoch);
    ledger.seedPoolVrf(
        new PoolDistribution(List.of(new PoolDistribution.PoolStake(POOL, VRF, 1L, 1L, 9L)), 9L));
    ledger.seedDelegations(Map.of(STAKER, POOL));
    ledger.seedRewards(Map.of(STAKER, 0L));
    return ledger;
  }

  private static StakeSnapshot snapshotStake() {
    return new StakeSnapshot(Map.of(STAKER, 9L), Map.of(STAKER, POOL));
  }

  private static Map<Voter, Vote> allYesVotes() {
    return Map.of(
        new Voter(Role.DREP_KEY, DREP.hash()),
        Vote.YES,
        new Voter(Role.POOL_KEY, POOL),
        Vote.YES,
        new Voter(Role.CC_HOT_KEY, HOT.hash()),
        Vote.YES);
  }

  private static ProposalProcedure proposal(GovAction action, long deposit) {
    return new ProposalProcedure(deposit, rewardAccount(STAKER), action);
  }

  private static GovActionId action(int fill, int index) {
    return new GovActionId(bytes(32, fill), index);
  }

  private static LedgerStateEventProjection.Credential neutral(Credential credential) {
    return new LedgerStateEventProjection.Credential(credential.isScript(), credential.hash());
  }

  private static byte[] rewardAccount(Credential credential) {
    byte[] reward = new byte[29];
    reward[0] = (byte) (credential.isScript() ? 0xf0 : 0xe0);
    System.arraycopy(credential.hash(), 0, reward, 1, 28);
    return reward;
  }

  private static byte[] protocol() {
    CborWriter writer = new CborWriter().writeArrayHeader(31);
    for (int index = 0; index < 31; index++) {
      if (index == 12) {
        writer.writeArrayHeader(2).writeUInt(9L).writeUInt(0L);
      } else if (index == 22) {
        writeRatios(writer, 5);
      } else if (index == 23) {
        writeRatios(writer, 10);
      } else if (index == 24) {
        writer.writeUInt(1L);
      } else if (index == 25) {
        writer.writeUInt(100L);
      } else {
        writer.writeUInt(0L);
      }
    }
    return writer.toByteArray();
  }

  private static void writeRatios(CborWriter writer, int count) {
    writer.writeArrayHeader(count);
    for (int index = 0; index < count; index++) {
      writer.writeArrayHeader(2).writeUInt(1L).writeUInt(2L);
    }
  }

  private static byte[] bytes(int count, int fill) {
    byte[] out = new byte[count];
    Arrays.fill(out, (byte) fill);
    return out;
  }
}
