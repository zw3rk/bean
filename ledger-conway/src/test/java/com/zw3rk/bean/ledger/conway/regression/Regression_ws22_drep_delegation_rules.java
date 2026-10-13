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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.DelegationCerts.TxDelegations;
import com.zw3rk.bean.ledger.conway.DelegationCerts.VoteDelegation;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * WS22 High 3. PV9 keeps a moved staker in the old DRep's set, so unreg of that DRep clears the
 * account. PV10 moves. Entering PV10 drops dangling delegations and rebuilds the sets. The account
 * map is what the gov checkpoint stores, so a resume still rejects the withdrawal.
 */
final class Regression_ws22_drep_delegation_rules {

  private static final Credential STAKER = key(0x11);
  private static final Credential OTHER = key(0x12);
  private static final Credential D1 = key(0x21);
  private static final Credential D2 = key(0x22);

  @Test
  void pv9UnregOfTheOldDRepClearsTheMovedStaker() {
    VoteDelegationState s =
        VoteDelegationState.EMPTY
            .applyAll(List.of(reg(D1, D2), deleg(STAKER, D1)), 9)
            .applyAll(List.of(deleg(STAKER, D2)), 9);
    assertTrue(s.delegatorsOf(D1).contains(STAKER), "bootstrap re-delegation leaves the old set");
    assertTrue(s.delegatorsOf(D2).contains(STAKER));
    assertEquals(cred(D2), s.delegationOf(STAKER).orElseThrow());

    s = s.applyAll(List.of(unreg(D1)), 9);
    assertTrue(s.delegationOf(STAKER).isEmpty(), "unreg of D1 clears the moved account");
    assertTrue(s.delegatorsOf(D2).contains(STAKER), "D2's stale reverse membership remains");
  }

  @Test
  void pv10UnregOfTheOldDRepDoesNotClearTheMovedStaker() {
    VoteDelegationState s =
        VoteDelegationState.EMPTY
            .applyAll(List.of(reg(D1, D2), deleg(STAKER, D1)), 10)
            .applyAll(List.of(deleg(STAKER, D2)), 10);
    assertFalse(s.delegatorsOf(D1).contains(STAKER), "PV10 re-delegation moves");
    assertEquals(cred(D2), s.delegationOf(STAKER).orElseThrow());

    s = s.applyAll(List.of(unreg(D1)), 10);
    assertEquals(cred(D2), s.delegationOf(STAKER).orElseThrow(), "D2's delegator stays");
  }

  @Test
  void pv10MigrationClearsDanglingDelegationsAndRebuildsSets() {
    VoteDelegationState s =
        VoteDelegationState.EMPTY.applyAll(
            List.of(reg(D2), deleg(STAKER, D1), deleg(OTHER, D2)), 9);
    s = s.migrateIntoProtocolVersion10();
    assertTrue(s.delegationOf(STAKER).isEmpty(), "delegation to an unregistered DRep is dangling");
    assertEquals(cred(D2), s.delegationOf(OTHER).orElseThrow());
    assertEquals(Set.of(OTHER), s.delegatorsOf(D2));
    assertTrue(s.delegatorsOf(D1).isEmpty());
  }

  @Test
  void resumeAcrossTheGovCheckpointKeepsTheWithdrawalRejection() {
    VoteDelegationState cleared =
        VoteDelegationState.EMPTY
            .applyAll(List.of(reg(D1), deleg(STAKER, D1)), 10)
            .applyAll(List.of(unreg(D1)), 10);
    assertTrue(cleared.delegationOf(STAKER).isEmpty());
    GovStateCheckpointCodec.GovStateCheckpoint restored =
        GovStateCheckpointCodec.decode(GovStateCheckpointCodec.encode(GovState.EMPTY, cleared));
    assertTrue(
        restored.voteDelegation().delegationOf(STAKER).isEmpty(),
        "the checkpointed account map stays empty, so the withdrawal is still rejected");
  }

  @Test
  void theSigmaIndexMatchesTheBootstrapAndTheMigration() {
    LedgerState ledger = new LedgerState();
    ledger.setDRepDelegationProtocolMajor(9, Set.of());
    // D1 and D2 are registered DReps, as in pv9UnregOfTheOldDRepClearsTheMovedStaker above.
    ledger.seedDRepDeposits(java.util.Map.of(D1, 500_000_000L, D2, 500_000_000L));
    ledger.seedDRepDelegators(java.util.Map.of(D1, Set.of(STAKER)));
    ledger.applyStakeCerts(move(STAKER, D2));
    assertEquals(Set.of(STAKER), ledger.delegatorsOf(D1), "PV9 insert leaves D1");
    assertEquals(Set.of(STAKER), ledger.delegatorsOf(D2));
    ledger.applyStakeCerts(drop(D1));
    assertTrue(ledger.drepDelegationCleared(STAKER));
    assertTrue(ledger.delegatorsOf(D2).contains(STAKER));

    LedgerState post = new LedgerState();
    post.setDRepDelegationProtocolMajor(9, Set.of());
    post.seedDRepDelegators(java.util.Map.of(D2, Set.of(OTHER)));
    post.setDRepDelegationProtocolMajor(10, Set.of(D2));
    assertEquals(Set.of(OTHER), post.delegatorsOf(D2));
    assertFalse(post.drepDelegationCleared(OTHER));
  }

  private static TxDelegations reg(Credential... dreps) {
    return new TxDelegations(List.of(), List.of(dreps), List.of());
  }

  private static TxDelegations deleg(Credential staker, Credential drep) {
    return new TxDelegations(List.of(new VoteDelegation(staker, cred(drep))), List.of(), List.of());
  }

  private static TxDelegations unreg(Credential drep) {
    return new TxDelegations(List.of(), List.of(), List.of(drep));
  }

  private static DRep cred(Credential drep) {
    return new DRep.Credentialed(drep);
  }

  private static com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts move(
      Credential staker, Credential drep) {
    return certs(
        new com.zw3rk.bean.ledger.conway.StakeDelegationCerts.DRepDelegatorChange.Move(
            staker, drep));
  }

  private static com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts drop(
      Credential drep) {
    return certs(
        new com.zw3rk.bean.ledger.conway.StakeDelegationCerts.DRepDelegatorChange.DropDRep(
            drep));
  }

  private static com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts certs(
      com.zw3rk.bean.ledger.conway.StakeDelegationCerts.DRepDelegatorChange change) {
    return new com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        java.util.Map.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(change));
  }

  private static Credential key(int b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) b);
    return Credential.keyHash(hash);
  }
}
