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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.DelegationCerts.CertificateStep;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.DelegationCerts.VoteDelegation;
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
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Events;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Q5: the accounting fold applies a vote-delegation certificate by the rules of the protocol
 * version in force, keeps the per-DRep delegator sets it built, and rebuilds them when the chain
 * enters protocol version 10. It folded every certificate as a version-10 move, rebuilt the sets
 * one-to-one from the account map after each transaction, and never ran the version-10 migration.
 *
 * <p>The rules, cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/}:
 *
 * <ul>
 *   <li>In the bootstrap phase a re-delegation adds the account to the new DRep's {@code
 *       drepDelegs} and leaves it in the old one's ({@code preserveIncorrectDelegation = pvMajor pv
 *       < natVersion @10}, {@code Conway/Rules/Deleg.hs:291, :301, :335, :359-368}).
 *   <li>{@code unreg_drep} clears the delegation of every account in the DRep's {@code drepDelegs},
 *       whatever that account points at ({@code Conway/Rules/GovCert.hs:245-254}).
 *   <li>The epoch boundary that enters protocol version 10 empties every {@code drepDelegs},
 *       removes an account's delegation to a DRep that is not registered, and puts each remaining
 *       account in the set of the DRep it points at ({@code updateDRepDelegations}, {@code
 *       Conway/Rules/HardFork.hs:75-76, :82-105}).
 * </ul>
 *
 * <p>{@code cardano-ledger-conway-1.22.1.0} has the same three rules ({@code Deleg.hs} and {@code
 * HardFork.hs} at the same lines, {@code GovCert.hs:248-257}).
 */
final class Regression_q5_bootstrap_vote_delegation_folds_at_its_protocol_version {

  private static final byte[] POOL = bytes(28, 0x61);
  private static final byte[] VRF = bytes(32, 0x62);
  private static final Credential STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final Credential VOTING_DREP = Credential.keyHash(bytes(28, 0x72));
  private static final Credential COLD = Credential.keyHash(bytes(28, 0x73));
  private static final Credential HOT = Credential.keyHash(bytes(28, 0x74));
  private static final Credential OLD_DREP = Credential.keyHash(bytes(28, 0x81));
  private static final Credential NEW_DREP = Credential.keyHash(bytes(28, 0x82));
  private static final Credential UNREGISTERED_DREP = Credential.keyHash(bytes(28, 0x83));
  private static final Credential MOVER = Credential.keyHash(bytes(28, 0x91));
  private static final Credential DANGLER = Credential.keyHash(bytes(28, 0x92));

  private int nextTx = 0x20;

  // ---- fails before the fix ------------------------------------------------------------------

  /**
   * Protocol version 9. An account delegates to one DRep and then to another: it is now in both
   * delegator sets. The first DRep unregisters, and the account's delegation is cleared although it
   * points at the second.
   */
  @Test
  void inVersion9UnregisteringTheOldDRepClearsAReDelegatedAccount() {
    LedgerAccountingGovernanceState state = seeded(GovState.EMPTY, Map.of());
    state = fold(state, 9, register(OLD_DREP), register(NEW_DREP));
    state = fold(state, 9, delegate(MOVER, OLD_DREP));
    state = fold(state, 9, delegate(MOVER, NEW_DREP));
    assertEquals(Optional.of(drep(NEW_DREP)), state.voteDelegation().delegationOf(MOVER));
    assertEquals(
        Set.of(MOVER),
        state.voteDelegation().drepDelegs().get(OLD_DREP),
        "the old DRep's drepDelegs keeps the account through the bootstrap phase");

    LedgerAccountingGovernanceState after = fold(state, 9, unregister(OLD_DREP));

    assertEquals(
        Optional.empty(),
        after.voteDelegation().delegationOf(MOVER),
        "unreg_drep clears every account of its drepDelegs");
    LedgerAccountingGovernanceState restored =
        LedgerAccountingGovernanceState.decode(state.encode());
    assertArrayEquals(state.encode(), restored.encode());
    assertEquals(
        Optional.empty(),
        fold(restored, 9, unregister(OLD_DREP)).voteDelegation().delegationOf(MOVER),
        "a checkpoint carries the delegator sets");
  }

  /**
   * Protocol version 9 admits a delegation to a DRep that is not registered. The boundary that
   * enacts the hard fork to version 10 removes it, so the stake does not count for that credential
   * when it registers later.
   */
  @Test
  void enteringVersion10DropsADelegationToAnUnregisteredDRep() {
    GovActionId hardFork = new GovActionId(bytes(32, 0x40), 0);
    GovState gov =
        GovState.seeded(
            Map.of(
                hardFork,
                new ProposalProcedure(
                    5L,
                    rewardAccount(STAKER),
                    new GovAction.HardForkInitiation(
                        Optional.empty(), new Governance.ProtocolVersion(10L, 0L)))),
            Map.of(
                hardFork,
                Map.of(
                    new Voter(Role.DREP_KEY, VOTING_DREP.hash()),
                    Vote.YES,
                    new Voter(Role.POOL_KEY, POOL),
                    Vote.YES,
                    new Voter(Role.CC_HOT_KEY, HOT.hash()),
                    Vote.YES)));
    LedgerAccountingGovernanceState state = seeded(gov, Map.of(hardFork, 10L));
    state = fold(state, 9, register(NEW_DREP));
    state = fold(state, 9, delegate(MOVER, NEW_DREP), delegate(DANGLER, UNREGISTERED_DREP));
    assertEquals(
        Optional.of(drep(UNREGISTERED_DREP)), state.voteDelegation().delegationOf(DANGLER));
    LedgerState ledger = ledgerAt(0L);
    ledger.seedProposalDeposits(gov.tabledProposals(), Map.of(hardFork, 10L));

    Boundary boundary = state.enact(ledger, protocol(9), 1L, true);

    assertEquals(List.of(hardFork), boundary.enacted());
    assertArrayEquals(protocol(10), boundary.candidateProtocol(), "version 10 is in force");
    assertEquals(10, ledger.drepDelegationProtocolMajor(), "certificate index follows enactment");
    VoteDelegationState migrated = boundary.state().voteDelegation();
    assertEquals(
        Optional.empty(),
        migrated.delegationOf(DANGLER),
        "updateDRepDelegations removes a delegation to a DRep that is not registered");
    assertEquals(Optional.of(drep(NEW_DREP)), migrated.delegationOf(MOVER));
    assertEquals(Set.of(MOVER), migrated.drepDelegs().get(NEW_DREP));

    // The credential registers under version 10: the account dropped above is not its delegator.
    LedgerAccountingGovernanceState later = fold(boundary.state(), 10, register(UNREGISTERED_DREP));
    assertEquals(Optional.empty(), later.voteDelegation().delegationOf(DANGLER));
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /**
   * Protocol version 10: a re-delegation moves the account out of the old DRep's set, so
   * unregistering the old DRep leaves the new delegation in place.
   */
  @Test
  void fromVersion10AReDelegationMovesAndTheOldDRepsUnregistrationLeavesIt() {
    LedgerAccountingGovernanceState state = seeded(GovState.EMPTY, Map.of());
    state = fold(state, 10, register(OLD_DREP), register(NEW_DREP));
    state = fold(state, 10, delegate(MOVER, OLD_DREP));
    state = fold(state, 10, delegate(MOVER, NEW_DREP));
    assertTrue(!state.voteDelegation().drepDelegs().containsKey(OLD_DREP), "the account moved");

    LedgerAccountingGovernanceState after = fold(state, 10, unregister(OLD_DREP));

    assertEquals(Optional.of(drep(NEW_DREP)), after.voteDelegation().delegationOf(MOVER));
    assertEquals(Set.of(MOVER), after.voteDelegation().drepDelegs().get(NEW_DREP));
  }

  /**
   * Protocol version 9, no re-delegation: unregistering a DRep clears its own delegators and leaves
   * another DRep's alone, as before.
   */
  @Test
  void inVersion9UnregisteringADRepClearsItsOwnDelegatorsOnly() {
    LedgerAccountingGovernanceState state = seeded(GovState.EMPTY, Map.of());
    state = fold(state, 9, register(OLD_DREP), register(NEW_DREP));
    state = fold(state, 9, delegate(MOVER, OLD_DREP), delegate(DANGLER, NEW_DREP));

    LedgerAccountingGovernanceState after = fold(state, 9, unregister(OLD_DREP));

    assertEquals(Optional.empty(), after.voteDelegation().delegationOf(MOVER));
    assertEquals(Optional.of(drep(NEW_DREP)), after.voteDelegation().delegationOf(DANGLER));
  }

  // ---- helpers -------------------------------------------------------------------------------

  /** Folds one transaction of {@code steps}, in that certificate order, at {@code major}. */
  private LedgerAccountingGovernanceState fold(
      LedgerAccountingGovernanceState state, int major, CertificateStep... steps) {
    List<VoteDelegation> votes = new ArrayList<>();
    List<Credential> registrations = new ArrayList<>();
    List<Credential> unregistrations = new ArrayList<>();
    for (CertificateStep step : steps) {
      switch (step) {
        case CertificateStep.Delegate vote -> votes.add(vote.delegation());
        case CertificateStep.RegisterDRep registered -> registrations.add(registered.drep());
        case CertificateStep.UnregisterDRep unregistered ->
            unregistrations.add(unregistered.drep());
        case CertificateStep.DeregisterStake ignored -> throw new IllegalArgumentException();
      }
    }
    DelegationCerts.TxDelegations delegations =
        new DelegationCerts.TxDelegations(
            votes, registrations, unregistrations, List.of(), List.of(), List.of(steps));
    return state.apply(
        bytes(32, nextTx++),
        Governance.TxGovernance.EMPTY,
        delegations,
        new Events(List.of(), List.of(), List.of(), List.of(), List.of(), List.of()),
        0L,
        20L,
        7L,
        major);
  }

  private static CertificateStep register(Credential drep) {
    return new CertificateStep.RegisterDRep(drep);
  }

  private static CertificateStep unregister(Credential drep) {
    return new CertificateStep.UnregisterDRep(drep);
  }

  private static CertificateStep delegate(Credential staker, Credential drep) {
    return new CertificateStep.Delegate(new VoteDelegation(staker, drep(drep)));
  }

  private static DRep drep(Credential credential) {
    return new DRep.Credentialed(credential);
  }

  /**
   * A governance state at epoch 0 with one authorized committee member, one registered DRep that
   * holds all the pulser's stake, and {@code gov} tabled.
   */
  private static LedgerAccountingGovernanceState seeded(
      GovState gov, Map<GovActionId, Long> expiry) {
    return LedgerAccountingGovernanceState.fromSnapshot(
        new SnapshotGovState(
            gov,
            Map.of(COLD, 20L),
            Ratio.of(1L, 2L),
            expiry,
            List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
            new DRepStakeDistribution(Map.of(drep(VOTING_DREP), 9L)),
            Map.of(VOTING_DREP, 20L),
            Map.of(Credential.keyHash(POOL), 9L)),
        VoteDelegationState.restore(Map.of(STAKER, drep(VOTING_DREP)), Set.of(VOTING_DREP)),
        Map.of(COLD, Optional.of(HOT)),
        0L);
  }

  private static LedgerState ledgerAt(long epoch) {
    LedgerState ledger = new LedgerState();
    StakeSnapshot snapshot = new StakeSnapshot(Map.of(STAKER, 9L), Map.of(STAKER, POOL));
    ledger.seedSnapshots(snapshot, snapshot, snapshot, epoch);
    ledger.seedPoolVrf(
        new PoolDistribution(List.of(new PoolDistribution.PoolStake(POOL, VRF, 1L, 1L, 9L)), 9L));
    ledger.seedDelegations(Map.of(STAKER, POOL));
    ledger.seedRewards(Map.of(STAKER, 0L));
    return ledger;
  }

  /** A Conway parameter array at protocol version {@code major}.0 whose thresholds are all zero. */
  private static byte[] protocol(long major) {
    CborWriter writer = new CborWriter().writeArrayHeader(31);
    for (int index = 0; index < 31; index++) {
      if (index == 12) {
        writer.writeArrayHeader(2).writeUInt(major).writeUInt(0L);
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

  private static byte[] rewardAccount(Credential credential) {
    byte[] reward = new byte[29];
    reward[0] = (byte) (credential.isScript() ? 0xf0 : 0xe0);
    System.arraycopy(credential.hash(), 0, reward, 1, 28);
    return reward;
  }

  private static byte[] bytes(int count, int fill) {
    byte[] value = new byte[count];
    Arrays.fill(value, (byte) fill);
    return value;
  }
}
