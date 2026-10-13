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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.CertificateStep;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.DelegationCerts.TxDelegations;
import com.zw3rk.bean.ledger.conway.DelegationCerts.VoteDelegation;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * N4. {@code drepDelegs} is a field of a registered DRep's state, so a vote delegation can only
 * join the set of a DRep that is registered when the certificate is applied.
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/Conway}:
 *
 * <ul>
 *   <li>{@code Rules/Deleg.hs:223-229}: in the bootstrap phase (major 9) the DELEG rule does not
 *       require the target DRep to be registered. From major 10 it does.
 *   <li>{@code Rules/Deleg.hs:366-368}: the bootstrap insert is {@code Map.adjust (drepDelegsL %~
 *       Set.insert stakeCred) dRepCred} on {@code vsDReps}. {@code Map.adjust} leaves the map as it
 *       is for a key it does not hold, so nothing is recorded for an unregistered DRep. The
 *       account's own pointer is set regardless ({@code :377-379}).
 *   <li>{@code Rules/GovCert.hs:229}: a registration starts with {@code drepDelegs = mempty}.
 *   <li>{@code Rules/GovCert.hs:245-254}: an unregistration clears the account pointer of exactly
 *       the members of that set.
 *   <li>{@code Rules/HardFork.hs:82-105}: entering major 10 rebuilds every set from the account
 *       pointers and drops a pointer at a DRep that is not registered then.
 * </ul>
 *
 * The same lines at cardano-ledger-conway-1.22.1.0, except {@code GovCert.hs:232} and {@code
 * :248-257}.
 */
final class Regression_n4_bootstrap_delegation_to_an_unregistered_drep_joins_no_set {

  private static final int BOOTSTRAP = VoteDelegationState.CONWAY_GENESIS_MAJOR;

  private static final Credential STAKER = key(0x11);
  private static final Credential OTHER = key(0x12);
  private static final Credential D1 = key(0x21);
  private static final Credential D2 = key(0x22);

  /**
   * The staker delegates to D1 before D1 is registered, D1 registers, the staker moves to the
   * registered D2, D1 unregisters. D1's set was empty when it registered and the move did not add
   * to it, so the unregistration clears nobody: the staker still delegates to D2, through the
   * major-10 migration too.
   */
  @Test
  void aStakerThatMovedOffAnUnregisteredDRepKeepsItsDelegationWhenThatDRepUnregisters() {
    VoteDelegationState s =
        VoteDelegationState.EMPTY
            .applyAll(List.of(deleg(STAKER, D1)), BOOTSTRAP)
            .applyAll(List.of(reg(D1, D2)), BOOTSTRAP)
            .applyAll(List.of(deleg(STAKER, D2)), BOOTSTRAP)
            .applyAll(List.of(unreg(D1)), BOOTSTRAP);

    assertEquals(
        cred(D2),
        s.delegationOf(STAKER).orElse(null),
        "D1 registered with an empty set, so its unregistration clears nobody");
    assertEquals(Set.of(STAKER), s.delegatorsOf(D2));

    VoteDelegationState migrated = s.migrateIntoProtocolVersion10();
    assertEquals(cred(D2), migrated.delegationOf(STAKER).orElse(null), "kept into major 10");
    assertEquals(Set.of(STAKER), migrated.delegatorsOf(D2));
  }

  /**
   * One transaction whose certificates are, in order, the delegation to D1 and then D1's
   * registration. The delegation met no D1, so D1's set is empty. The account still points at D1:
   * D1's unregistration leaves it, and when D1 is registered again at the major-10 migration the
   * pointer is kept and the staker joins the set.
   */
  @Test
  void aDelegationAppliedBeforeTheDRepRegistersIsNotInItsSet() {
    VoteDelegation vote = new VoteDelegation(STAKER, cred(D1));
    TxDelegations delegationThenRegistration =
        new TxDelegations(
            List.of(vote),
            List.of(D1),
            List.of(),
            List.of(),
            List.of(),
            List.of(new CertificateStep.Delegate(vote), new CertificateStep.RegisterDRep(D1)));

    VoteDelegationState s =
        VoteDelegationState.EMPTY.applyAll(List.of(delegationThenRegistration), BOOTSTRAP);
    assertEquals(cred(D1), s.delegationOf(STAKER).orElse(null), "the account points at D1");
    assertTrue(s.isRegistered(D1));
    assertEquals(Set.of(), s.delegatorsOf(D1), "D1 registered with drepDelegs = mempty");

    s = s.applyAll(List.of(unreg(D1)), BOOTSTRAP);
    assertEquals(
        cred(D1), s.delegationOf(STAKER).orElse(null), "nobody was in the set that was cleared");

    VoteDelegationState migrated =
        s.applyAll(List.of(reg(D1)), BOOTSTRAP).migrateIntoProtocolVersion10();
    assertEquals(cred(D1), migrated.delegationOf(STAKER).orElse(null));
    assertEquals(Set.of(STAKER), migrated.delegatorsOf(D1), "the migration rebuilds the set");
  }

  /**
   * The valid neighbour. One transaction registers D1 and then delegates to it: the staker is in
   * D1's set. The bootstrap re-delegation to D2 leaves it there (issue #4772, {@code
   * Deleg.hs:354-368}), so D1's unregistration clears the moved account, and only that one.
   */
  @Test
  void aBootstrapDelegationToARegisteredDRepJoinsItsSetAndStaysThereWhenTheStakerMoves() {
    VoteDelegationState s =
        VoteDelegationState.EMPTY.applyAll(
            List.of(
                new TxDelegations(
                    List.of(new VoteDelegation(STAKER, cred(D1))), List.of(D1, D2), List.of()),
                deleg(OTHER, D2)),
            BOOTSTRAP);
    assertEquals(Set.of(STAKER), s.delegatorsOf(D1), "registered before the delegation applied");

    s = s.applyAll(List.of(deleg(STAKER, D2)), BOOTSTRAP);
    assertEquals(Set.of(STAKER), s.delegatorsOf(D1), "the bootstrap move leaves the old set");
    assertEquals(Set.of(STAKER, OTHER), s.delegatorsOf(D2));
    assertEquals(cred(D2), s.delegationOf(STAKER).orElse(null));

    s = s.applyAll(List.of(unreg(D1)), BOOTSTRAP);
    assertTrue(s.delegationOf(STAKER).isEmpty(), "D1's unregistration clears its stale member");
    assertEquals(cred(D2), s.delegationOf(OTHER).orElse(null), "D2's other delegator is untouched");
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

  private static Credential key(int b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) b);
    return Credential.keyHash(hash);
  }
}
