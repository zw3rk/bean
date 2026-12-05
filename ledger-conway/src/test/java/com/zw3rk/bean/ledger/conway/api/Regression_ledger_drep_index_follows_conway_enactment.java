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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.DelegationCerts.CertificateStep;
import com.zw3rk.bean.ledger.conway.DelegationCerts.VoteDelegation;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingGovernanceState.Boundary;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Events;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The accounting provider's {@link LedgerState} keeps its own DRep-delegation index, versioned by
 * {@code drepDelegationProtocolMajor}. Upstream runs the version-10 migration on the ledger cert
 * state at the hard fork ({@code updateDRepDelegations}, cardano-ledger {@code a8202cd7f3}, {@code
 * Conway/Rules/HardFork.hs:75-76, :82-105}, applied to {@code lsCertStateL}), so the boundary that
 * enacts protocol version 10 must advance the ledger index too. Before the fix, {@code
 * complete(..., install = true)} migrated only the governance-side {@link VoteDelegationState} and
 * left the ledger index at 9: unregistering the old DRep afterwards cleared an account that had
 * already moved away.
 */
final class Regression_ledger_drep_index_follows_conway_enactment {

  private static final byte[] POOL = bytes(28, 0x61);
  private static final byte[] VRF = bytes(32, 0x62);
  private static final Credential STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final Credential VOTING_DREP = Credential.keyHash(bytes(28, 0x72));
  private static final Credential COLD = Credential.keyHash(bytes(28, 0x73));
  private static final Credential HOT = Credential.keyHash(bytes(28, 0x74));
  private static final Credential OLD_DREP = Credential.keyHash(bytes(28, 0x81));
  private static final Credential NEW_DREP = Credential.keyHash(bytes(28, 0x82));
  private static final Credential MOVER = Credential.keyHash(bytes(28, 0x91));

  private int nextTx = 0x40;

  /**
   * Fails before the fix: the ledger index stays at 9 across the fork, so the old DRep's set still
   * holds the moved account and unregistering it clears the delegation that points at the new DRep.
   */
  @Test
  void enactmentAdvancesLedgerIndexAndOldDRepUnregisterKeepsMovedDelegator() {
    GovActionId hardFork = new GovActionId(bytes(32, 0x40), 0);
    LedgerAccountingGovernanceState state = seeded(hardForkGov(hardFork), Map.of(hardFork, 10L));
    state = fold(state, 9, register(OLD_DREP), register(NEW_DREP));
    state = fold(state, 9, delegate(MOVER, OLD_DREP));
    state = fold(state, 9, delegate(MOVER, NEW_DREP));

    LedgerState ledger = ledgerAt(0L);
    ledgerCerts(
        ledger,
        new StakeDelegationCerts.DRepDelegatorChange.RegisterDRep(OLD_DREP),
        new StakeDelegationCerts.DRepDelegatorChange.RegisterDRep(NEW_DREP),
        new StakeDelegationCerts.DRepDelegatorChange.Move(MOVER, OLD_DREP),
        new StakeDelegationCerts.DRepDelegatorChange.Move(MOVER, NEW_DREP));
    assertEquals(
        Set.of(MOVER),
        ledger.delegatorsOf(OLD_DREP),
        "bootstrap keeps the moved account in the old DRep's ledger set");

    state.enact(ledger, protocol(9), 1L, true);

    assertEquals(10, ledger.drepDelegationProtocolMajor(), "ledger index follows enactment");
    assertFalse(
        ledger.delegatorsOf(OLD_DREP).contains(MOVER),
        "migration drops the moved account from the old DRep's ledger set");
    assertEquals(Set.of(MOVER), ledger.delegatorsOf(NEW_DREP));

    ledgerCerts(ledger, new StakeDelegationCerts.DRepDelegatorChange.DropDRep(OLD_DREP));

    assertFalse(
        ledger.drepDelegationCleared(MOVER),
        "unregistering the old DRep must not clear an account that moved away");
    assertEquals(Set.of(MOVER), ledger.delegatorsOf(NEW_DREP));
  }

  /** Monitor mode ({@code install = false}) must leave the ledger index alone, as before. */
  @Test
  void monitorModeLeavesLedgerIndexAlone() {
    GovActionId hardFork = new GovActionId(bytes(32, 0x41), 0);
    LedgerAccountingGovernanceState state = seeded(hardForkGov(hardFork), Map.of(hardFork, 10L));
    state = fold(state, 9, register(OLD_DREP), register(NEW_DREP));
    state = fold(state, 9, delegate(MOVER, OLD_DREP));

    LedgerState ledger = ledgerAt(0L);
    ledgerCerts(
        ledger,
        new StakeDelegationCerts.DRepDelegatorChange.RegisterDRep(OLD_DREP),
        new StakeDelegationCerts.DRepDelegatorChange.Move(MOVER, OLD_DREP));

    state.enact(ledger, protocol(9), 1L, false);

    assertEquals(9, ledger.drepDelegationProtocolMajor());
    assertEquals(Set.of(MOVER), ledger.delegatorsOf(OLD_DREP));
  }

  /** After the fork the ledger index moves again: a re-delegation leaves the previous set. */
  @Test
  void afterEnactmentLedgerMovesReDelegations() {
    GovActionId hardFork = new GovActionId(bytes(32, 0x42), 0);
    LedgerAccountingGovernanceState state = seeded(hardForkGov(hardFork), Map.of(hardFork, 10L));
    state = fold(state, 9, register(OLD_DREP), register(NEW_DREP));
    state = fold(state, 9, delegate(MOVER, OLD_DREP), delegate(MOVER, NEW_DREP));

    LedgerState ledger = ledgerAt(0L);
    ledgerCerts(
        ledger,
        new StakeDelegationCerts.DRepDelegatorChange.RegisterDRep(OLD_DREP),
        new StakeDelegationCerts.DRepDelegatorChange.RegisterDRep(NEW_DREP),
        new StakeDelegationCerts.DRepDelegatorChange.Move(MOVER, OLD_DREP),
        new StakeDelegationCerts.DRepDelegatorChange.Move(MOVER, NEW_DREP));

    state.enact(ledger, protocol(9), 1L, true);
    assertEquals(10, ledger.drepDelegationProtocolMajor());

    ledgerCerts(ledger, new StakeDelegationCerts.DRepDelegatorChange.Move(MOVER, OLD_DREP));

    assertEquals(Set.of(MOVER), ledger.delegatorsOf(OLD_DREP));
    assertTrue(
        ledger.delegatorsOf(NEW_DREP).isEmpty(), "a version-10 re-delegation moves the account");
  }

  // ---- helpers -------------------------------------------------------------------------------

  private static GovState hardForkGov(GovActionId hardFork) {
    return GovState.seeded(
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
                new Governance.Voter(Governance.Role.DREP_KEY, VOTING_DREP.hash()),
                Governance.Vote.YES,
                new Governance.Voter(Governance.Role.POOL_KEY, POOL),
                Governance.Vote.YES,
                new Governance.Voter(Governance.Role.CC_HOT_KEY, HOT.hash()),
                Governance.Vote.YES)));
  }

  private static byte[] rewardAccount(Credential credential) {
    byte[] reward = new byte[29];
    reward[0] = (byte) (credential.isScript() ? 0xf0 : 0xe0);
    System.arraycopy(credential.hash(), 0, reward, 1, 28);
    return reward;
  }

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

  private static void ledgerCerts(
      LedgerState ledger, StakeDelegationCerts.DRepDelegatorChange... changes) {
    ledger.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            Map.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(changes)));
  }

  private static CertificateStep register(Credential drep) {
    return new CertificateStep.RegisterDRep(drep);
  }

  private static CertificateStep delegate(Credential staker, Credential drep) {
    return new CertificateStep.Delegate(new VoteDelegation(staker, drep(drep)));
  }

  private static DelegationCerts.DRep drep(Credential credential) {
    return new DelegationCerts.DRep.Credentialed(credential);
  }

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
    ledger.seedDRepDelegationProtocolMajor(9);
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

  private static byte[] bytes(int length, int fill) {
    byte[] out = new byte[length];
    java.util.Arrays.fill(out, (byte) fill);
    return out;
  }
}
