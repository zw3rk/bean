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

import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.bytes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.neutral;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.rational;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.rewardAccount;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CommitteeMemberView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CommitteeView;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Q18: an enacted {@code UpdateCommittee} that adds a cold credential already on the committee
 * renews that member's term and keeps its hot key (or its resignation). The accounting fold
 * replaced every added member by a new one with no hot key, so the member's later votes stopped
 * counting, and the committee could fall below its minimum size, while the chain still counted
 * them.
 *
 * <p>The rules, cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/
 * Conway/}: ENACT changes the committee's term map only, {@code Map.union membersToAdd
 * (currentMembers `Map.withoutKeys` membersToRemove)} ({@code Rules/Enact.hs:108-111, :118-131});
 * the hot keys and resignations are a separate map in the {@code VState}, which the boundary keeps
 * for every member of the new committee, {@code Map.intersection creds members} ({@code
 * Rules/Epoch.hs:347, :423-427}). {@code cardano-ledger-conway-1.22.1.0} has the same rules ({@code
 * Enact.hs:108-111, :118-131}; {@code Epoch.hs:350, :426-430}).
 */
final class Regression_q18_update_committee_keeps_a_continuing_members_hot_key {

  private static final Credential STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final byte[] POOL = bytes(28, 0x61);
  private static final Credential SEATED = Credential.keyHash(bytes(28, 0x73));
  private static final Credential SEATED_HOT = Credential.keyHash(bytes(28, 0x74));
  private static final Credential RESIGNED = Credential.keyHash(bytes(28, 0x75));
  private static final Credential NEWCOMER = Credential.keyHash(bytes(28, 0x76));
  private static final long SNAPSHOT_EPOCH = 5L;
  private static final long OLD_TERM = 20L;
  private static final long NEW_TERM = 40L;
  private static final GovActionId UPDATE = new GovActionId(bytes(32, 0x18), 0);

  // ---- fails before the fix ------------------------------------------------------------------

  /**
   * The update re-adds both seated members with a later term. The one with a hot key keeps it, so
   * its Yes on a later action counts; the one that resigned stays resigned.
   */
  @Test
  void aReAddedMemberKeepsItsHotKeyAndAResignedOneStaysResigned() {
    LedgerAccountingGovernanceState renewed =
        enactUpdate(
            List.of(),
            List.of(
                new Governance.CommitteeMember(SEATED, NEW_TERM),
                new Governance.CommitteeMember(RESIGNED, NEW_TERM)));

    CommitteeMemberView seated = member(renewed.committee().orElseThrow(), SEATED);
    assertEquals(Optional.of(neutral(SEATED_HOT)), seated.hot(), "the hot key is kept");
    assertEquals(NEW_TERM, seated.termEpoch(), "the term is renewed");
    assertFalse(seated.resigned());
    CommitteeMemberView resigned = member(renewed.committee().orElseThrow(), RESIGNED);
    assertTrue(resigned.resigned(), "the resignation is kept");
    assertEquals(NEW_TERM, resigned.termEpoch());

    assertEquals(
        rational(1L, 1L),
        committeeRatioOfAYesFromTheSeatedMember(renewed),
        "the re-added member's Yes counts");
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /**
   * A member the update adds for the first time starts with no hot key; a member it removes leaves;
   * a member it does not name keeps its hot key and its term.
   */
  @Test
  void aNewMemberHasNoHotKeyARemovedOneLeavesAndAnUnnamedOneIsUntouched() {
    LedgerAccountingGovernanceState updated =
        enactUpdate(List.of(RESIGNED), List.of(new Governance.CommitteeMember(NEWCOMER, NEW_TERM)));

    CommitteeView committee = updated.committee().orElseThrow();
    assertEquals(2, committee.members().size());
    CommitteeMemberView newcomer = member(committee, NEWCOMER);
    assertEquals(Optional.empty(), newcomer.hot());
    assertFalse(newcomer.resigned());
    assertEquals(NEW_TERM, newcomer.termEpoch());
    CommitteeMemberView seated = member(committee, SEATED);
    assertEquals(Optional.of(neutral(SEATED_HOT)), seated.hot());
    assertEquals(OLD_TERM, seated.termEpoch());
    assertEquals(rational(1L, 1L), committeeRatioOfAYesFromTheSeatedMember(updated));
  }

  /**
   * A state seeded at epoch 5 with {@link #SEATED} (hot key {@link #SEATED_HOT}) and {@link
   * #RESIGNED} on the committee, both to epoch 20, and the update tabled; the boundary into epoch 6
   * enacts it (every threshold 0, nothing else to wait for).
   */
  private static LedgerAccountingGovernanceState enactUpdate(
      List<Credential> removed, List<Governance.CommitteeMember> added) {
    GovAction.UpdateCommittee update =
        new GovAction.UpdateCommittee(
            Optional.empty(),
            removed,
            added,
            new Governance.UnitInterval(BigInteger.ONE, BigInteger.TWO));
    Map<Credential, Long> members = new LinkedHashMap<>();
    members.put(SEATED, OLD_TERM);
    members.put(RESIGNED, OLD_TERM);
    Map<Credential, Optional<Credential>> authorizations = new LinkedHashMap<>();
    authorizations.put(SEATED, Optional.of(SEATED_HOT));
    authorizations.put(RESIGNED, Optional.empty());
    LedgerAccountingGovernanceState seeded =
        LedgerAccountingGovernanceState.fromSnapshot(
            new SnapshotGovState(
                GovState.seeded(Map.of(UPDATE, proposal(update)), Map.of()),
                members,
                Ratio.of(1L, 2L),
                Map.of(UPDATE, SNAPSHOT_EPOCH + 10L),
                List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
                new DRepStakeDistribution(Map.of()),
                Map.of(),
                Map.of()),
            VoteDelegationState.EMPTY,
            authorizations,
            SNAPSHOT_EPOCH);
    LedgerAccountingGovernanceState.Boundary boundary =
        seeded.enact(
            ledgerAt(SNAPSHOT_EPOCH + 1), ProjectionGovernanceChain.protocol(0L, 1L), 6L, false);
    assertEquals(List.of(UPDATE), boundary.enacted(), "the update is enacted");
    return boundary.state();
  }

  /** The committee ratio of an info action on which only {@link #SEATED_HOT} votes, Yes. */
  private static LedgerAccountingProvider.RationalView committeeRatioOfAYesFromTheSeatedMember(
      LedgerAccountingGovernanceState state) {
    GovActionId info = new GovActionId(bytes(32, 0x19), 0);
    LedgerAccountingGovernanceState tabled =
        state.apply(
            info.txId(),
            new Governance.TxGovernance(List.of(proposal(new GovAction.InfoAction())), Map.of()),
            DelegationCerts.TxDelegations.EMPTY,
            LedgerStateEventProjection.Events.EMPTY,
            SNAPSHOT_EPOCH + 1,
            20L,
            10L);
    LedgerAccountingGovernanceState voted =
        tabled.apply(
            bytes(32, 0x1A),
            new Governance.TxGovernance(
                List.of(),
                Map.of(new Voter(Role.CC_HOT_KEY, SEATED_HOT.hash()), Map.of(info, Vote.YES))),
            DelegationCerts.TxDelegations.EMPTY,
            LedgerStateEventProjection.Events.EMPTY,
            SNAPSHOT_EPOCH + 1,
            20L,
            10L);
    return voted
        .actionTally(
            new LedgerGovernanceProjection.ActionId(info.txId(), info.index()),
            ledgerAt(SNAPSHOT_EPOCH + 1),
            ProjectionGovernanceChain.protocol(0L, 1L))
        .orElseThrow()
        .committee()
        .orElseThrow();
  }

  private static CommitteeMemberView member(CommitteeView committee, Credential cold) {
    return committee.members().stream()
        .filter(member -> member.cold().equals(neutral(cold)))
        .findFirst()
        .orElseThrow();
  }

  private static ProposalProcedure proposal(GovAction action) {
    return new ProposalProcedure(4L, rewardAccount(STAKER), action);
  }

  private static LedgerState ledgerAt(long epoch) {
    return ProjectionGovernanceChain.ledgerAt(epoch, Map.of(STAKER, 9L), Map.of(STAKER, POOL));
  }
}
