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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingGovernanceState.Boundary;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ActionTallyView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CommitteeView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.RationalView;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.CommitteeHotAuthorized;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.CredentialDRep;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.DRepRegistered;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Events;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.VoteDelegated;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class LedgerAccountingGovernanceStateTest {

  private static final byte[] POOL = bytes(28, 0x61);
  private static final byte[] VRF = bytes(32, 0x62);
  private static final Credential STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final Credential DREP = Credential.keyHash(bytes(28, 0x72));
  private static final Credential COLD = Credential.keyHash(bytes(28, 0x73));
  private static final Credential HOT = Credential.keyHash(bytes(28, 0x74));
  private static final Credential COLD_2 = Credential.keyHash(bytes(28, 0x75));

  /**
   * The epoch {@link #proposalLivesOneBoundaryPastExpiryAndIsRemovedAtTheNext} tables its action
   * in.
   */
  private static final long TABLED_IN = 5L;

  /** The {@code govActionLifetime} it tables that action under. */
  private static final long GOV_ACTION_LIFETIME = 7L;

  /** {@code gasExpiresAfter = proposedIn + govActionLifetime} (upstream {@code Gov.hs:417}). */
  private static final long EXPIRES_AFTER = TABLED_IN + GOV_ACTION_LIFETIME;

  @Test
  void genesisCommitteeStaysHiddenUntilActivationThenEnactsExactly() {
    LedgerAccountingGovernanceState pending =
        LedgerAccountingGovernanceState.fromGenesis(genesisCommittee());
    byte[] pendingCheckpoint = pending.encode();

    assertTrue(pending.committee().isEmpty());
    assertThrows(
        IllegalStateException.class,
        () ->
            pending.apply(
                bytes(32, 0x3F),
                Governance.TxGovernance.EMPTY,
                DelegationCerts.TxDelegations.EMPTY,
                emptyEvents(),
                0L,
                0L,
                0L));
    assertArrayEquals(
        pendingCheckpoint, LedgerAccountingGovernanceState.decode(pendingCheckpoint).encode());

    LedgerAccountingGovernanceState active =
        LedgerAccountingGovernanceState.decode(pendingCheckpoint).activateGenesis(0L);
    CommitteeView initial = active.committee().orElseThrow();
    assertTrue(initial.present());
    assertEquals(OptionalLong.of(0L), initial.currentEpoch());
    assertEquals(rational(1L, 2L), initial.threshold());
    assertEquals(1, initial.members().size());
    assertEquals(neutral(COLD), initial.members().getFirst().cold());
    assertTrue(initial.members().getFirst().hot().isEmpty());
    assertEquals(20L, initial.members().getFirst().termEpoch());

    Events authorization =
        new Events(
            List.of(),
            List.of(new CommitteeHotAuthorized(neutral(COLD), neutral(HOT))),
            List.of(),
            List.of(),
            List.of(),
            List.of());
    LedgerAccountingGovernanceState authorized =
        active.apply(
            bytes(32, 0x40),
            Governance.TxGovernance.EMPTY,
            DelegationCerts.TxDelegations.EMPTY,
            authorization,
            0L,
            3L,
            7L);
    GovActionId updateId = action(0x41, 0);
    GovAction.UpdateCommittee update =
        new GovAction.UpdateCommittee(
            Optional.empty(),
            List.of(COLD),
            List.of(new Governance.CommitteeMember(COLD_2, 30L)),
            new Governance.UnitInterval(BigInteger.valueOf(2L), BigInteger.valueOf(3L)));
    LedgerAccountingGovernanceState tabled =
        authorized.apply(
            updateId.txId(),
            new Governance.TxGovernance(List.of(proposal(update, 5L)), Map.of()),
            DelegationCerts.TxDelegations.EMPTY,
            emptyEvents(),
            0L,
            3L,
            7L);
    LedgerState ledger = ledgerAt(0L);
    ledger.seedProposalDeposits(tabled.govState().tabledProposals(), Map.of(updateId, 10L));

    assertTrue(
        tabled
            .actionTally(
                new LedgerGovernanceProjection.ActionId(updateId.txId(), updateId.index()),
                ledger,
                protocol())
            .isPresent());
    // T5: the update was tabled after the boundary that activated the committee, so the set that
    // boundary froze does not hold it. The boundary into epoch 1 ratifies nothing; the boundary
    // into epoch 2 ratifies the set frozen entering epoch 1.
    Boundary frozen = tabled.enact(ledger, protocol(), 1L, false);
    assertEquals(List.of(), frozen.enacted());
    ledger.seedSnapshots(snapshotStake(), snapshotStake(), snapshotStake(), 1L);
    Boundary boundary = frozen.state().enact(ledger, frozen.candidateProtocol(), 2L, false);

    assertEquals(List.of(updateId), boundary.enacted());
    assertEquals(Optional.of(updateId), boundary.state().relation().committee());
    CommitteeView evolved = boundary.state().committee().orElseThrow();
    assertEquals(rational(2L, 3L), evolved.threshold());
    assertEquals(1, evolved.members().size());
    assertEquals(neutral(COLD_2), evolved.members().getFirst().cold());
    assertArrayEquals(
        boundary.state().encode(),
        LedgerAccountingGovernanceState.decode(boundary.state().encode()).encode());
  }

  @Test
  void genesisCommitteeParsingFailsClosed() {
    assertThrows(
        IllegalArgumentException.class, () -> LedgerAccountingGovernanceState.fromGenesis("{}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerAccountingGovernanceState.fromGenesis(
                genesisCommittee().replace("keyHash-", "unknown-")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerAccountingGovernanceState.fromGenesis(
                genesisCommittee().replace("\"denominator\": 2", "\"denominator\": 0")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerAccountingGovernanceState.fromGenesis(
                genesisCommittee().replace(": 20", ": 1.5")));
  }

  @Test
  void emptyGenesisCommitteeRemainsPresentAndBareThresholdIsExact() {
    LedgerAccountingGovernanceState active =
        LedgerAccountingGovernanceState.fromGenesis(
                """
                {
                  "committee": {
                    "members": {},
                    "threshold": 0.67
                  }
                }
                """)
            .activateGenesis(12L);

    CommitteeView committee = active.committee().orElseThrow();
    assertTrue(committee.present());
    assertTrue(committee.members().isEmpty());
    assertEquals(OptionalLong.of(12L), committee.currentEpoch());
    assertEquals(rational(67L, 100L), committee.threshold());
    assertEquals(
        rational(0L, 1L),
        LedgerAccountingGovernanceState.fromGenesis(
                """
                {
                  "committee": {
                    "members": {},
                    "threshold": 0
                  }
                }
                """)
            .activateGenesis(12L)
            .committee()
            .orElseThrow()
            .threshold());
  }

  @Test
  void allGovernanceArmsAndSupplementalStateRoundTripDeterministically() {
    List<GovAction> actions =
        List.of(
            new GovAction.ParameterChange(
                Optional.empty(),
                new CborWriter().writeMapHeader(0).toByteArray(),
                Optional.empty()),
            new GovAction.HardForkInitiation(
                Optional.empty(), new Governance.ProtocolVersion(10L, 0L)),
            new GovAction.TreasuryWithdrawals(),
            new GovAction.NoConfidence(Optional.empty()),
            new GovAction.UpdateCommittee(Optional.empty()),
            new GovAction.NewConstitution(Optional.empty()),
            new GovAction.InfoAction());
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    Map<GovActionId, Long> expiries = new LinkedHashMap<>();
    for (int index = 0; index < actions.size(); index++) {
      GovActionId id = action(0x10, index);
      tabled.put(id, proposal(actions.get(index), 3L));
      expiries.put(id, 10L + index);
    }
    SnapshotGovState snapshot =
        snapshot(
            GovState.seeded(tabled, Map.of()),
            expiries,
            Map.of(COLD, 20L),
            Ratio.of(2L, 3L),
            new DRepStakeDistribution(Map.of()));
    VoteDelegationState votes = VoteDelegationState.restore(Map.of(), Set.of());
    LedgerAccountingGovernanceState state =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot, votes, Map.of(COLD, Optional.of(HOT)), 5L);

    byte[] first = state.encode();
    LedgerAccountingGovernanceState restored = LedgerAccountingGovernanceState.decode(first);

    assertArrayEquals(first, restored.encode());
    assertEquals(
        actions.stream().map(Object::getClass).collect(java.util.stream.Collectors.toSet()),
        restored.govState().tabledProposals().values().stream()
            .map(ProposalProcedure::action)
            .map(Object::getClass)
            .collect(java.util.stream.Collectors.toSet()));
    CommitteeView committee = restored.committee().orElseThrow();
    assertTrue(committee.present());
    assertEquals(OptionalLong.of(5L), committee.currentEpoch());
    assertEquals(1, committee.members().size());
    assertEquals(neutral(HOT), committee.members().getFirst().hot().orElseThrow());
  }

  @Test
  void applyIsImmutableAndCheckpointsExactRegistryAndProposalExpiry() {
    LedgerAccountingGovernanceState before =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot(
                GovState.EMPTY,
                Map.of(),
                Map.of(COLD, 20L),
                Ratio.of(2L, 3L),
                new DRepStakeDistribution(Map.of())),
            VoteDelegationState.EMPTY,
            Map.of(),
            5L);
    byte[] txId = bytes(32, 0x20);
    Governance.TxGovernance governance =
        new Governance.TxGovernance(List.of(proposal(new GovAction.InfoAction(), 4L)), Map.of());
    DelegationCerts.TxDelegations delegations =
        new DelegationCerts.TxDelegations(
            List.of(new DelegationCerts.VoteDelegation(STAKER, new DRep.Credentialed(DREP))),
            List.of(DREP),
            List.of());
    Events events =
        new Events(
            List.of(),
            List.of(new CommitteeHotAuthorized(neutral(COLD), neutral(HOT))),
            List.of(new VoteDelegated(neutral(STAKER), new CredentialDRep(neutral(DREP)))),
            List.of(),
            List.of(new DRepRegistered(neutral(DREP), 0L, Optional.empty())),
            List.of());

    LedgerAccountingGovernanceState after =
        before.apply(txId, governance, delegations, events, 5L, 3L, 7L);
    LedgerAccountingGovernanceState restored =
        LedgerAccountingGovernanceState.decode(after.encode());
    LedgerState ledger = ledgerAt(5L);

    assertEquals(0, before.govState().tabledCount());
    assertTrue(before.committee().orElseThrow().members().getFirst().hot().isEmpty());
    assertEquals(1, after.govState().tabledCount());
    assertEquals(OptionalLong.of(9L), after.drepVotingPower(neutral(DREP), ledger));
    assertEquals(
        neutral(HOT), restored.committee().orElseThrow().members().getFirst().hot().orElseThrow());
    assertArrayEquals(after.encode(), restored.encode());
    assertFalse(Arrays.equals(before.encode(), after.encode()));
  }

  @Test
  void tallyUsesDrepSpoAndCommitteeVoterRoles() {
    GovActionId id = action(0x30, 0);
    Map<Voter, Vote> voters =
        Map.of(
            new Voter(Role.DREP_KEY, DREP.hash()),
            Vote.YES,
            new Voter(Role.POOL_KEY, POOL),
            Vote.YES,
            new Voter(Role.CC_HOT_KEY, HOT.hash()),
            Vote.YES);
    GovState gov =
        GovState.seeded(
            Map.of(id, proposal(new GovAction.NoConfidence(Optional.empty()), 5L)),
            Map.of(id, voters));
    DRep credentialed = new DRep.Credentialed(DREP);
    LedgerAccountingGovernanceState state =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot(
                gov,
                Map.of(id, 10L),
                Map.of(COLD, 20L),
                Ratio.of(1L, 2L),
                new DRepStakeDistribution(Map.of(credentialed, 9L))),
            VoteDelegationState.restore(Map.of(STAKER, credentialed), Set.of(DREP)),
            Map.of(COLD, Optional.of(HOT)),
            5L);

    ActionTallyView tally =
        state
            .actionTally(
                new LedgerGovernanceProjection.ActionId(id.txId(), id.index()),
                ledgerAt(5L),
                protocol())
            .orElseThrow();

    assertEquals(BigInteger.ONE, tally.drep().numerator());
    assertEquals(BigInteger.ONE, tally.drep().denominator());
    assertEquals(BigInteger.ONE, tally.spo().numerator());
    assertEquals(BigInteger.ONE, tally.spo().denominator());
    assertEquals(BigInteger.ONE, tally.committee().orElseThrow().numerator());
    assertEquals(BigInteger.ONE, tally.committee().orElseThrow().denominator());
  }

  @Test
  void enactAdvancesRelationReturnsDepositAndEvolvesCommitteeThenNoConfidence() {
    GovActionId updateId = action(0x40, 0);
    GovAction.UpdateCommittee update =
        new GovAction.UpdateCommittee(
            Optional.empty(),
            List.of(COLD),
            List.of(new Governance.CommitteeMember(COLD_2, 30L)),
            new Governance.UnitInterval(BigInteger.ONE, BigInteger.valueOf(2L)));
    GovState gov =
        GovState.seeded(Map.of(updateId, proposal(update, 5L)), Map.of(updateId, allYesVotes()));
    DRep credentialed = new DRep.Credentialed(DREP);
    LedgerAccountingGovernanceState before =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot(
                gov,
                Map.of(updateId, 10L),
                Map.of(COLD, 20L),
                Ratio.of(1L, 2L),
                new DRepStakeDistribution(Map.of(credentialed, 9L))),
            VoteDelegationState.restore(Map.of(STAKER, credentialed), Set.of(DREP)),
            Map.of(COLD, Optional.of(HOT)),
            0L);
    LedgerState ledger = ledgerAt(0L);
    ProposalProcedure updateProposal = gov.proposal(updateId).orElseThrow();
    ledger.seedProposalDeposits(Map.of(updateId, updateProposal), Map.of(updateId, 10L));

    Boundary updateBoundary = before.enact(ledger, protocol(), 1L, false);

    assertEquals(Optional.of(updateId), updateBoundary.state().relation().committee());
    assertEquals(0, updateBoundary.state().govState().tabledCount());
    assertEquals(1, before.govState().tabledCount());
    CommitteeView evolved = updateBoundary.state().committee().orElseThrow();
    assertTrue(evolved.present());
    assertEquals(neutral(COLD_2), evolved.members().getFirst().cold());
    assertEquals(5L, ledger.rewardBalanceOf(STAKER));
    assertArrayEquals(protocol(), updateBoundary.candidateProtocol());

    GovActionId noConfidenceId = action(0x41, 0);
    Governance.TxGovernance noConfidence =
        new Governance.TxGovernance(
            List.of(proposal(new GovAction.NoConfidence(Optional.of(updateId)), 6L)), Map.of());
    LedgerAccountingGovernanceState withNoConfidence =
        updateBoundary
            .state()
            .apply(
                noConfidenceId.txId(),
                noConfidence,
                DelegationCerts.TxDelegations.EMPTY,
                emptyEvents(),
                1L,
                3L,
                7L);
    ledger.seedSnapshots(snapshotStake(), snapshotStake(), snapshotStake(), 1L);
    ledger.seedProposalDeposits(
        withNoConfidence.govState().tabledProposals(), Map.of(noConfidenceId, 8L));

    // T5: the motion was tabled in epoch 1, after the boundary that froze the set the boundary into
    // epoch 2 ratifies; the boundary into epoch 3 ratifies it.
    Boundary motionFrozen =
        withNoConfidence.enact(ledger, updateBoundary.candidateProtocol(), 2L, false);
    assertEquals(List.of(), motionFrozen.enacted());
    ledger.seedSnapshots(snapshotStake(), snapshotStake(), snapshotStake(), 2L);
    Boundary noConfidenceBoundary =
        motionFrozen.state().enact(ledger, motionFrozen.candidateProtocol(), 3L, false);

    assertFalse(noConfidenceBoundary.state().committee().orElseThrow().present());
    assertEquals(Optional.of(noConfidenceId), noConfidenceBoundary.state().relation().committee());
    assertEquals(0, noConfidenceBoundary.state().govState().tabledCount());
  }

  @Test
  void strictDecodeRejectsUnorderedMapsWidenedIntegersAndInconsistentState() {
    Credential secondDrep = Credential.scriptHash(bytes(28, 0x76));
    GovActionId id = action(0x50, 0);
    SnapshotGovState snapshot =
        new SnapshotGovState(
            GovState.seeded(Map.of(id, proposal(new GovAction.InfoAction(), 3L)), Map.of()),
            Map.of(),
            Ratio.ZERO,
            Map.of(id, 12L),
            List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
            new DRepStakeDistribution(Map.of()),
            Map.of(DREP, 10L, secondDrep, 11L),
            Map.of());
    LedgerAccountingGovernanceState state =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot,
            VoteDelegationState.restore(Map.of(), Set.of(DREP, secondDrep)),
            Map.of(),
            5L);
    List<byte[]> fields = topLevelFields(state.encode());

    CborWriter unorderedDreps = new CborWriter().writeMapHeader(2);
    writeCredential(unorderedDreps, secondDrep);
    unorderedDreps.writeUInt(11L);
    writeCredential(unorderedDreps, DREP);
    unorderedDreps.writeUInt(10L);
    assertThrows(
        IllegalStateException.class,
        () ->
            LedgerAccountingGovernanceState.decode(
                replaceField(fields, 9, unorderedDreps.toByteArray())));

    assertThrows(
        IllegalStateException.class,
        () ->
            LedgerAccountingGovernanceState.decode(
                replaceField(fields, 5, new byte[] {(byte) 0x18, 0x05})));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerAccountingGovernanceState.decode(
                replaceField(fields, 5, new byte[] {(byte) 0x20})));

    CborWriter nonzeroThreshold = new CborWriter().writeArrayHeader(2).writeUInt(1L).writeUInt(1L);
    List<byte[]> unavailableFields =
        topLevelFields(
            LedgerAccountingGovernanceState.unavailable(
                    GovState.EMPTY, VoteDelegationState.EMPTY, GovRelation.ROOT)
                .encode());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerAccountingGovernanceState.decode(
                replaceField(unavailableFields, 7, nonzeroThreshold.toByteArray())));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerAccountingGovernanceState.fromSnapshot(
                new SnapshotGovState(
                    snapshot.govState(),
                    snapshot.committeeMembers(),
                    snapshot.committeeThreshold(),
                    Map.of(),
                    snapshot.roots(),
                    snapshot.dRepDistribution(),
                    snapshot.dRepExpiry(),
                    snapshot.poolStakes()),
                VoteDelegationState.EMPTY,
                Map.of(),
                5L));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            LedgerAccountingGovernanceState.fromSnapshot(
                new SnapshotGovState(
                    GovState.EMPTY,
                    Map.of(),
                    Ratio.ZERO,
                    Map.of(id, 12L),
                    List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
                    new DRepStakeDistribution(Map.of()),
                    Map.of(),
                    Map.of()),
                VoteDelegationState.EMPTY,
                Map.of(),
                5L));
  }

  @Test
  void drepRemainsActiveThroughExpiryAndExpiresImmediatelyAfter() {
    DRep credentialed = new DRep.Credentialed(DREP);
    SnapshotGovState snapshot =
        new SnapshotGovState(
            GovState.EMPTY,
            Map.of(),
            Ratio.ZERO,
            Map.of(),
            List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
            new DRepStakeDistribution(Map.of(credentialed, 9L)),
            Map.of(DREP, 5L),
            Map.of());
    LedgerAccountingGovernanceState atExpiry =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot,
            VoteDelegationState.restore(Map.of(STAKER, credentialed), Set.of(DREP)),
            Map.of(),
            5L);

    assertEquals(OptionalLong.of(9L), atExpiry.drepVotingPower(neutral(DREP), ledgerAt(5L)));

    LedgerAccountingGovernanceState afterExpiry =
        atExpiry.apply(
            bytes(32, 0x51),
            Governance.TxGovernance.EMPTY,
            DelegationCerts.TxDelegations.EMPTY,
            emptyEvents(),
            6L,
            3L,
            7L);

    assertTrue(afterExpiry.drepVotingPower(neutral(DREP), ledgerAt(6L)).isEmpty());
  }

  /**
   * The tightness pin for the RATIFY expiry boundary. An action tabled in epoch P with {@code
   * govActionLifetime = L} has {@code gasExpiresAfter = P + L} ({@code Conway/Rules/Gov.hs:417})
   * and is removed only once {@code gasExpiresAfter < reCurrentEpoch} ({@code
   * Conway/Rules/Ratify.hs:357}, cardano-ledger {@code 9edd1c66}). {@code reCurrentEpoch} is the
   * epoch that just <em>completed</em>, one behind the boundary being entered: {@code
   * setFreshDRepPulsingState eNo} builds the pulser at the boundary into {@code eNo} with {@code
   * dpCurrentEpoch = epochNo} ({@code Conway/Rules/Epoch.hs:372}) and it is consumed one boundary
   * later, supplying {@code reCurrentEpoch = dpCurrentEpoch} ({@code
   * Governance/DRepPulser.hs:404}).
   *
   * <p>So the action is <b>still tabled</b> at the boundary entering {@code expiresAfter + 1} and
   * <b>gone</b> entering {@code expiresAfter + 2} — both directions asserted below, because only
   * the pair pins the boundary. Upstream pins the same pair end to end in {@code
   * Test/Cardano/Ledger/Conway/Imp/EpochSpec.hs} ("Proposals survive multiple epochs without any
   * activity": with lifetime 4 the proposal survives {@code passNEpochs 5} and is gone after one
   * more, over the comment {@code -- + 2 epochs to pass to get the desired effect}). bean
   * previously removed it entering {@code expiresAfter + 1} — one boundary early.
   */
  @Test
  void proposalLivesOneBoundaryPastExpiryAndIsRemovedAtTheNext() {
    byte[] txId = bytes(32, 0x52);
    GovActionId id = new GovActionId(txId, 0);
    LedgerAccountingGovernanceState initial =
        LedgerAccountingGovernanceState.fromSnapshot(
            new SnapshotGovState(
                GovState.EMPTY,
                Map.of(),
                Ratio.ZERO,
                Map.of(),
                List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
                new DRepStakeDistribution(Map.of()),
                Map.of(),
                Map.of()),
            VoteDelegationState.EMPTY,
            Map.of(),
            TABLED_IN);
    LedgerAccountingGovernanceState tabled =
        initial.apply(
            txId,
            new Governance.TxGovernance(
                List.of(proposal(new GovAction.InfoAction(), 3L)), Map.of()),
            DelegationCerts.TxDelegations.EMPTY,
            emptyEvents(),
            TABLED_IN,
            3L,
            GOV_ACTION_LIFETIME);

    // Entering expiresAfter itself: plainly still live.
    Boundary atExpiry = tabled.enact(ledgerAt(EXPIRES_AFTER), protocol(), EXPIRES_AFTER, false);

    assertTrue(atExpiry.expired().isEmpty());
    assertTrue(atExpiry.state().govState().proposal(id).isPresent());

    // Entering expiresAfter + 1 — the boundary bean used to remove it at. The completed epoch is
    // still expiresAfter, so the action must survive, deposit included.
    Boundary pastExpiry =
        atExpiry
            .state()
            .enact(
                ledgerAt(EXPIRES_AFTER + 1),
                atExpiry.candidateProtocol(),
                EXPIRES_AFTER + 1,
                false);

    assertTrue(pastExpiry.expired().isEmpty(), "not expired one boundary early");
    assertTrue(
        pastExpiry.state().govState().proposal(id).isPresent(),
        "still tabled entering expiresAfter + 1");

    // Entering expiresAfter + 2 — the completed epoch has passed expiresAfter, so it is removed.
    Boundary afterExpiry =
        pastExpiry
            .state()
            .enact(
                ledgerAt(EXPIRES_AFTER + 2),
                pastExpiry.candidateProtocol(),
                EXPIRES_AFTER + 2,
                false);

    assertEquals(List.of(id), afterExpiry.expired(), "removed entering expiresAfter + 2");
    assertTrue(afterExpiry.state().govState().proposal(id).isEmpty());
  }

  /**
   * The per-transaction path carries the already-validated pulser forward without rescanning its
   * whole DRep expiry map, while the added proposal expiry is still validated and enforced: a
   * snapshot seeded with a populated pulser expiry map tables a proposal that the boundaries then
   * expire exactly on schedule.
   */
  @Test
  void applyCarriesPopulatedPulserAndStillEnforcesAddedExpiry() {
    Map<Credential, Long> pulserExpiries = new LinkedHashMap<>();
    for (int i = 0; i < 512; i++) {
      byte[] hash = bytes(28, 0x01);
      hash[0] = (byte) (i >>> 8);
      hash[1] = (byte) i;
      pulserExpiries.put(Credential.keyHash(hash), 20L);
    }
    byte[] txId = bytes(32, 0x53);
    GovActionId id = new GovActionId(txId, 0);
    LedgerAccountingGovernanceState initial =
        LedgerAccountingGovernanceState.fromSnapshot(
            new SnapshotGovState(
                GovState.EMPTY,
                Map.of(),
                Ratio.ZERO,
                Map.of(),
                List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
                new DRepStakeDistribution(Map.of()),
                pulserExpiries,
                Map.of()),
            VoteDelegationState.EMPTY,
            Map.of(),
            TABLED_IN);
    LedgerAccountingGovernanceState tabled =
        initial.apply(
            txId,
            new Governance.TxGovernance(List.of(proposal(new GovAction.InfoAction(), 3L)), Map.of()),
            DelegationCerts.TxDelegations.EMPTY,
            emptyEvents(),
            TABLED_IN,
            3L,
            GOV_ACTION_LIFETIME);

    assertEquals(1, tabled.govState().tabledCount());
    LedgerAccountingGovernanceState restored =
        LedgerAccountingGovernanceState.decode(tabled.encode());
    assertArrayEquals(tabled.encode(), restored.encode());

    Boundary atExpiry = tabled.enact(ledgerAt(EXPIRES_AFTER), protocol(), EXPIRES_AFTER, false);
    assertTrue(atExpiry.expired().isEmpty());
    assertTrue(atExpiry.state().govState().proposal(id).isPresent());

    Boundary pastExpiry =
        atExpiry
            .state()
            .enact(
                ledgerAt(EXPIRES_AFTER + 1),
                atExpiry.candidateProtocol(),
                EXPIRES_AFTER + 1,
                false);
    assertTrue(pastExpiry.expired().isEmpty(), "not expired one boundary early");
    assertTrue(
        pastExpiry.state().govState().proposal(id).isPresent(),
        "still tabled entering expiresAfter + 1");

    Boundary afterExpiry =
        pastExpiry
            .state()
            .enact(
                ledgerAt(EXPIRES_AFTER + 2), pastExpiry.candidateProtocol(), EXPIRES_AFTER + 2, false);
    assertEquals(List.of(id), afterExpiry.expired(), "added expiry is still enforced");
    assertTrue(afterExpiry.state().govState().proposal(id).isEmpty());
  }

  /**
   * WS50: {@code enact} used to drop only {@code enactedIds ∪ expiredIds} and return only the
   * enacted deposits, leaving a descendant of an expired parent tabled with its deposit returning
   * late, at its own (later) expiry (cardano-ledger {@code a8202cd7f3}, {@code
   * Conway/Governance/Proposals.hs:465-504} {@code proposalsRemoveWithDescendants}; {@code
   * Conway/Rules/Epoch.hs:318-333} returns all of {@code allRemovedGovActions} at once; WS45's
   * preprod case: two live {@code ParameterChange} children of an expired parent). {@link
   * GovState#idsRemovedByEnactment} computes the whole set; both the removal and the deposit return
   * must use it.
   */
  @Test
  void enactRemovesAndReturnsTheDepositsOfDescendantsOfAnExpiredParent() {
    Credential parentReturn = Credential.keyHash(bytes(28, 0x90));
    Credential child1Return = Credential.keyHash(bytes(28, 0x91));
    Credential child2Return = Credential.keyHash(bytes(28, 0x92));
    byte[] parentTx = bytes(32, 0x93);
    GovActionId parentId = new GovActionId(parentTx, 0);
    GovAction.ParameterChange parentAction =
        new GovAction.ParameterChange(
            Optional.empty(), new CborWriter().writeMapHeader(0).toByteArray(), Optional.empty());

    LedgerAccountingGovernanceState initial =
        LedgerAccountingGovernanceState.fromSnapshot(
            new SnapshotGovState(
                GovState.EMPTY,
                Map.of(),
                Ratio.ZERO,
                Map.of(),
                List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
                new DRepStakeDistribution(Map.of()),
                Map.of(),
                Map.of()),
            VoteDelegationState.EMPTY,
            Map.of(),
            0L);
    LedgerAccountingGovernanceState withParent =
        initial.apply(
            parentTx,
            new Governance.TxGovernance(
                List.of(new ProposalProcedure(11L, rewardAccount(parentReturn), parentAction)),
                Map.of()),
            DelegationCerts.TxDelegations.EMPTY,
            emptyEvents(),
            0L,
            3L,
            2L); // govActionLifetime 2, tabled epoch 0 -> expiresAfter 2
    // T5: each boundary ratifies the set the one before it froze, so the fold crosses every
    // boundary up to the one under test.
    LedgerAccountingGovernanceState inEpochOne =
        withParent.enact(ledgerAt(1L), protocolMajor10(), 1L, false).state();

    byte[] childrenTx = bytes(32, 0x94);
    GovActionId child1Id = new GovActionId(childrenTx, 0);
    GovActionId child2Id = new GovActionId(childrenTx, 1);
    GovAction.ParameterChange child1Action =
        new GovAction.ParameterChange(
            Optional.of(parentId),
            new CborWriter().writeMapHeader(0).toByteArray(),
            Optional.empty());
    GovAction.ParameterChange child2Action =
        new GovAction.ParameterChange(
            Optional.of(parentId),
            new CborWriter().writeMapHeader(0).toByteArray(),
            Optional.empty());
    LedgerAccountingGovernanceState tabled =
        inEpochOne.apply(
            childrenTx,
            new Governance.TxGovernance(
                List.of(
                    new ProposalProcedure(12L, rewardAccount(child1Return), child1Action),
                    new ProposalProcedure(13L, rewardAccount(child2Return), child2Action)),
                Map.of()),
            DelegationCerts.TxDelegations.EMPTY,
            emptyEvents(),
            1L,
            3L,
            2L); // govActionLifetime 2, tabled epoch 1 -> expiresAfter 3, still live

    LedgerState ledger = ledgerAt(4L);
    ledger.seedRegisteredStake(List.of(parentReturn, child1Return, child2Return));
    ledger.seedProposalDeposits(
        tabled.govState().tabledProposals(), Map.of(parentId, 2L, child1Id, 3L, child2Id, 3L));

    // Entering epoch 4: reCurrentEpoch (ratify epoch) is 3. The parent (expiresAfter 2) is expired;
    // both children (expiresAfter 3) are not, individually. Post-bootstrap protocol (major 10) with
    // no committee: the committee gate for a ParameterChange is unhealthy -> NoVotingThreshold, so
    // none of the three can ratify regardless of votes -- exactly what isolates the expiry path.
    LedgerAccountingGovernanceState inEpochThree =
        tabled
            .enact(ledgerAt(2L), protocolMajor10(), 2L, false)
            .state()
            .enact(ledgerAt(3L), protocolMajor10(), 3L, false)
            .state();
    Boundary boundary = inEpochThree.enact(ledger, protocolMajor10(), 4L, false);

    assertEquals(List.of(parentId), boundary.expired(), "only the parent's own lifetime expired");
    assertTrue(boundary.state().govState().proposal(parentId).isEmpty());
    assertTrue(
        boundary.state().govState().proposal(child1Id).isEmpty(),
        "a descendant of an expired action is removed with it");
    assertTrue(
        boundary.state().govState().proposal(child2Id).isEmpty(),
        "a descendant of an expired action is removed with it");
    assertEquals(11L, ledger.rewardBalanceOf(parentReturn));
    assertEquals(
        12L,
        ledger.rewardBalanceOf(child1Return),
        "a descendant's deposit returns at the parent's expiry, not its own");
    assertEquals(
        13L,
        ledger.rewardBalanceOf(child2Return),
        "a descendant's deposit returns at the parent's expiry, not its own");
  }

  /**
   * WS50: the same defect, the enactment half. Upstream removes a competing sibling of an enacted
   * action (same chain purpose, same prev-action parent) together with the enacted one, and returns
   * both deposits at that boundary ({@code Conway/Governance/Proposals.hs:492-501}).
   */
  @Test
  void enactRemovesAndReturnsTheDepositOfACompetingSiblingOfAnEnactedAction() {
    GovActionId enactedId = action(0x95, 0);
    GovActionId siblingId = action(0x96, 0);
    Credential siblingReturn = Credential.keyHash(bytes(28, 0x97));
    GovAction.ParameterChange enactedAction =
        new GovAction.ParameterChange(
            Optional.empty(), new CborWriter().writeMapHeader(0).toByteArray(), Optional.empty());
    GovAction.ParameterChange siblingAction =
        new GovAction.ParameterChange(
            Optional.empty(), new CborWriter().writeMapHeader(0).toByteArray(), Optional.empty());
    GovState gov =
        GovState.seeded(
            Map.of(
                enactedId, new ProposalProcedure(9L, rewardAccount(STAKER), enactedAction),
                siblingId, new ProposalProcedure(6L, rewardAccount(siblingReturn), siblingAction)),
            Map.of(enactedId, allYesVotes()));
    DRep credentialed = new DRep.Credentialed(DREP);
    LedgerAccountingGovernanceState before =
        LedgerAccountingGovernanceState.fromSnapshot(
            snapshot(
                gov,
                Map.of(enactedId, 10L, siblingId, 10L),
                Map.of(COLD, 20L),
                Ratio.of(1L, 2L),
                new DRepStakeDistribution(Map.of(credentialed, 9L))),
            VoteDelegationState.restore(Map.of(STAKER, credentialed), Set.of(DREP)),
            Map.of(COLD, Optional.of(HOT)),
            0L);
    LedgerState ledger = ledgerAt(0L);
    ledger.seedRegisteredStake(List.of(siblingReturn));
    ledger.seedProposalDeposits(gov.tabledProposals(), Map.of(enactedId, 10L, siblingId, 10L));

    Boundary boundary = before.enact(ledger, protocol(), 1L, false);

    assertEquals(List.of(enactedId), boundary.enacted());
    assertTrue(boundary.state().govState().proposal(enactedId).isEmpty());
    assertTrue(
        boundary.state().govState().proposal(siblingId).isEmpty(),
        "a competing sibling is removed when its purpose enacts");
    assertEquals(9L, ledger.rewardBalanceOf(STAKER));
    assertEquals(
        6L, ledger.rewardBalanceOf(siblingReturn), "the competing sibling's deposit returns too");
  }

  private static SnapshotGovState snapshot(
      GovState gov,
      Map<GovActionId, Long> expiry,
      Map<Credential, Long> committee,
      Ratio threshold,
      DRepStakeDistribution distribution) {
    return new SnapshotGovState(
        gov,
        committee,
        threshold,
        expiry,
        List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
        distribution,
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

  private static Events emptyEvents() {
    return new Events(List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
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

  private static RationalView rational(long numerator, long denominator) {
    return new RationalView(BigInteger.valueOf(numerator), BigInteger.valueOf(denominator));
  }

  private static String genesisCommittee() {
    return """
    {
      "committee": {
        "members": {
          "keyHash-73737373737373737373737373737373737373737373737373737373": 20
        },
        "threshold": { "numerator": 1, "denominator": 2 }
      }
    }
    """;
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

  /**
   * {@link #protocol} with protocol major 10 (post-bootstrap): the DRep-gate waiver and the
   * committee min-size bypass no longer apply, so a {@code ParameterChange}/{@code
   * NewConstitution}/{@code HardForkInitiation}/{@code TreasuryWithdrawals} with no healthy
   * committee cannot ratify by any vote ({@code RatifyThresholds.committeeThreshold}'s {@code
   * NoVotingThreshold} case).
   */
  private static byte[] protocolMajor10() {
    CborWriter writer = new CborWriter().writeArrayHeader(31);
    for (int index = 0; index < 31; index++) {
      if (index == 12) {
        writer.writeArrayHeader(2).writeUInt(10L).writeUInt(0L);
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
      writer.writeTag(30L).writeArrayHeader(2).writeUInt(0L).writeUInt(1L);
    }
  }

  private static List<byte[]> topLevelFields(byte[] encoded) {
    CborReader reader = new CborReader(MemorySegment.ofArray(encoded));
    assertEquals(15L, reader.readArrayHeader());
    List<byte[]> fields = new ArrayList<>(15);
    for (int index = 0; index < 15; index++) {
      fields.add(reader.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    }
    assertFalse(reader.hasRemaining());
    return fields;
  }

  private static byte[] replaceField(List<byte[]> fields, int replaced, byte[] value) {
    CborWriter writer = new CborWriter().writeArrayHeader(fields.size());
    for (int index = 0; index < fields.size(); index++) {
      writer.writeEncoded(index == replaced ? value : fields.get(index));
    }
    return writer.toByteArray();
  }

  private static void writeCredential(CborWriter writer, Credential credential) {
    writer.writeArrayHeader(2).writeBool(credential.isScript()).writeBytes(credential.hash());
  }

  private static byte[] bytes(int count, int fill) {
    byte[] value = new byte[count];
    Arrays.fill(value, (byte) fill);
    return value;
  }
}
