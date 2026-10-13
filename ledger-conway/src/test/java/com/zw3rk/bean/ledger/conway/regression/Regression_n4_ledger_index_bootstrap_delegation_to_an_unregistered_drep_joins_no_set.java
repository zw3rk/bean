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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * N4, the second index. {@link LedgerState} keeps its own copy of {@code drepDelegs} ({@link
 * LedgerState#delegatorsOf}) and the set of accounts an {@code unreg_drep} cleared ({@link
 * LedgerState#drepDelegationCleared}), and the withdrawal rule reads the cleared set before the
 * account map. Like the account map ({@link VoteDelegationState}, {@code
 * Regression_n4_bootstrap_delegation_to_an_unregistered_drep_joins_no_set}), it must record a
 * bootstrap vote delegation only in the set of a DRep that is registered when the certificate is
 * applied, in certificate order.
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
 *   <li>{@code Rules/GovCert.hs:210-233}: a registration inserts the DRep into {@code vsDReps} with
 *       {@code drepDelegs = mempty} ({@code :229}); {@code :245} deletes it at unregistration. No
 *       other certificate changes which DReps {@code vsDReps} holds.
 *   <li>{@code Rules/GovCert.hs:245-254}: an unregistration clears the account pointer of exactly
 *       the members of that set.
 *   <li>{@code Rules/HardFork.hs:82-105}: entering major 10 rebuilds every set from the account
 *       pointers and drops a pointer at a DRep that is not registered then.
 *   <li>{@code Rules/Ledger.hs:395-396,489-504} {@code validateWithdrawalsDelegated}: from major 10
 *       a withdrawal from a key-hash account needs that account's pointer ({@code
 *       ConwayWdrlNotDelegatedToDRep}).
 * </ul>
 *
 * The same lines at cardano-ledger-conway-1.22.1.0, except {@code GovCert.hs:213-236} ({@code
 * :232}), {@code :248-257} and {@code Ledger.hs:409-410,503-518}.
 */
final class Regression_n4_ledger_index_bootstrap_delegation_to_an_unregistered_drep_joins_no_set {

  private static final byte[] STAKER = filled(28, 0x11);
  private static final byte[] D1 = filled(28, 0x21);
  private static final byte[] D2 = filled(28, 0x22);

  private static final Credential STAKER_CRED = Credential.keyHash(STAKER);
  private static final Credential D1_CRED = Credential.keyHash(D1);
  private static final Credential D2_CRED = Credential.keyHash(D2);

  private static final Transaction.Input FUNDS = new Transaction.Input(filled(32, 0x01), 0);
  private static final long COIN = 2_000_000L;

  /**
   * The staker delegates to D1 before D1 is registered, D1 registers, the staker moves to the
   * registered D2, D1 unregisters. D1's set was empty when it registered and the move did not add
   * to it, so the unregistration clears nobody: the staker is in D2's set and is not reported
   * cleared, through the major-10 migration too.
   */
  @Test
  void aStakerThatMovedOffAnUnregisteredDRepIsNotClearedWhenThatDRepUnregisters() {
    LedgerState ledger = bootstrapLedger();
    apply(ledger, regStake(STAKER));
    apply(ledger, voteDeleg(STAKER, D1)); // D1 is not registered: admitted at major 9
    apply(ledger, regDRep(D1), regDRep(D2));
    apply(ledger, voteDeleg(STAKER, D2));
    apply(ledger, unregDRep(D1));

    assertAll(
        () ->
            assertFalse(
                ledger.drepDelegationCleared(STAKER_CRED),
                "D1 registered with an empty set, so its unregistration clears nobody"),
        () -> assertEquals(Set.of(STAKER_CRED), ledger.delegatorsOf(D2_CRED)));

    ledger.setDRepDelegationProtocolMajor(
        VoteDelegationState.POST_BOOTSTRAP_MAJOR, Set.of(D2_CRED));
    assertAll(
        () -> assertFalse(ledger.drepDelegationCleared(STAKER_CRED), "kept into major 10"),
        () -> assertEquals(Set.of(STAKER_CRED), ledger.delegatorsOf(D2_CRED)));
  }

  /**
   * The same sequence, read by the rule it feeds. Both indexes fold the same wire certificates at
   * major 9 and cross into major 10; the withdrawal rule then reads the cleared set of {@link
   * LedgerState} before the account map. The account points at the registered D2, so the withdrawal
   * is not refused.
   */
  @Test
  void theWithdrawalOfAStakerThatMovedOffAnUnregisteredDRepIsNotRefused() {
    LedgerValidator validator =
        majorTenValidatorAfter(
            certs(regStake(STAKER)),
            certs(voteDeleg(STAKER, D1)),
            certs(regDRep(D1), regDRep(D2)),
            certs(voteDeleg(STAKER, D2)),
            certs(unregDRep(D1)));

    assertDoesNotThrow(() -> validator.applyBlockTransaction(withdrawalBy(STAKER)));
  }

  /**
   * One transaction whose certificates are, in order, the delegation to D1 and then D1's
   * registration. The delegation met no D1, so D1's set is empty and D1's unregistration clears
   * nobody. The account still points at D1: when D1 is registered again at the major-10 migration
   * the staker joins the set.
   */
  @Test
  void aDelegationAppliedBeforeTheDRepRegistersIsNotInItsSet() {
    LedgerState ledger = bootstrapLedger();
    apply(ledger, regStake(STAKER));
    apply(ledger, voteDeleg(STAKER, D1), regDRep(D1));
    assertEquals(Set.of(), ledger.delegatorsOf(D1_CRED), "D1 registered with drepDelegs = mempty");

    apply(ledger, unregDRep(D1));
    assertFalse(
        ledger.drepDelegationCleared(STAKER_CRED), "nobody was in the set that was cleared");

    apply(ledger, regDRep(D1));
    ledger.setDRepDelegationProtocolMajor(
        VoteDelegationState.POST_BOOTSTRAP_MAJOR, Set.of(D1_CRED));
    assertAll(
        () ->
            assertEquals(
                Set.of(STAKER_CRED),
                ledger.delegatorsOf(D1_CRED),
                "the migration rebuilds the set from the account pointer"),
        () -> assertFalse(ledger.drepDelegationCleared(STAKER_CRED)));
  }

  /**
   * A rollback puts back exactly what the block changed. The account points at the unregistered D1
   * and is in no set. Block 2 moves it to D2; block 3 deregisters the stake credential. Undoing
   * either leaves the account pointing at D1 and D1's set empty: D1's later unregistration clears
   * nobody, and the migration finds the pointer.
   */
  @Test
  void aRollbackRestoresAPointerAtAnUnregisteredDRepWithoutJoiningItsSet() {
    LedgerPoint p1 = new LedgerPoint(10, filled(32, 0x01));
    LedgerPoint p2 = new LedgerPoint(20, filled(32, 0x02));
    LedgerPoint p3 = new LedgerPoint(30, filled(32, 0x03));
    LedgerState ledger = bootstrapLedger();
    ledger.enableJournal(10);
    block(
        ledger,
        p1,
        certs(regStake(STAKER)),
        certs(voteDeleg(STAKER, D1)),
        certs(regDRep(D1), regDRep(D2)));
    block(ledger, p2, certs(voteDeleg(STAKER, D2)));
    block(ledger, p3, certs(unregStake(STAKER)));
    assertTrue(ledger.drepDelegationCleared(STAKER_CRED), "fixture: the deregistration clears it");

    ledger.rollbackTo(p2);
    assertAll(
        () -> assertFalse(ledger.drepDelegationCleared(STAKER_CRED)),
        () -> assertEquals(Set.of(STAKER_CRED), ledger.delegatorsOf(D2_CRED)),
        () -> assertEquals(Set.of(), ledger.delegatorsOf(D1_CRED)));

    ledger.rollbackTo(p1);
    assertAll(
        () -> assertEquals(Set.of(), ledger.delegatorsOf(D2_CRED), "the move is undone"),
        () ->
            assertEquals(
                Set.of(),
                ledger.delegatorsOf(D1_CRED),
                "the account was never in D1's set, so the undo does not put it there"));

    block(ledger, new LedgerPoint(20, filled(32, 0x04)), certs(unregStake(STAKER)));
    ledger.rollbackTo(p1);
    assertEquals(
        Set.of(), ledger.delegatorsOf(D1_CRED), "nor does the undo of a stake deregistration");

    apply(ledger, unregDRep(D1));
    assertFalse(ledger.drepDelegationCleared(STAKER_CRED), "D1's set was empty");
    apply(ledger, regDRep(D1));
    ledger.setDRepDelegationProtocolMajor(
        VoteDelegationState.POST_BOOTSTRAP_MAJOR, Set.of(D1_CRED, D2_CRED));
    assertEquals(
        Set.of(STAKER_CRED),
        ledger.delegatorsOf(D1_CRED),
        "the pointer at D1 came back with the rollback");
  }

  /**
   * The valid neighbour. The staker delegates to the registered D1 and is in its set. The bootstrap
   * re-delegation to D2 leaves it there (issue #4772, {@code Deleg.hs:354-368}), so D1's
   * unregistration clears the moved account, while D2's set still names it.
   */
  @Test
  void aBootstrapDelegationToARegisteredDRepJoinsItsSetAndIsClearedWithIt() {
    LedgerState ledger = bootstrapLedger();
    apply(ledger, regStake(STAKER), regDRep(D1), regDRep(D2));
    apply(ledger, voteDeleg(STAKER, D1));
    assertEquals(Set.of(STAKER_CRED), ledger.delegatorsOf(D1_CRED));

    apply(ledger, voteDeleg(STAKER, D2));
    assertEquals(Set.of(STAKER_CRED), ledger.delegatorsOf(D1_CRED), "the old set keeps it");
    assertEquals(Set.of(STAKER_CRED), ledger.delegatorsOf(D2_CRED));

    apply(ledger, unregDRep(D1));
    assertTrue(ledger.drepDelegationCleared(STAKER_CRED), "D1's set named the moved account");
    assertEquals(Set.of(STAKER_CRED), ledger.delegatorsOf(D2_CRED));
  }

  /**
   * The valid neighbour, read by the rule: D1 was registered when the staker delegated to it, so
   * its unregistration cleared the account that had since moved to D2, and the withdrawal is
   * refused.
   */
  @Test
  void theWithdrawalOfAStakerClearedWithARegisteredDRepIsRefused() {
    LedgerValidator validator =
        majorTenValidatorAfter(
            certs(regStake(STAKER), regDRep(D1), regDRep(D2)),
            certs(voteDeleg(STAKER, D1)),
            certs(voteDeleg(STAKER, D2)),
            certs(unregDRep(D1)));

    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> validator.applyBlockTransaction(withdrawalBy(STAKER)));
    assertEquals(
        ConwayApplyTxErr.WithdrawalsNotDelegatedToDRep.class,
        refused.structuredError().orElseThrow().getClass());
  }

  /**
   * The valid neighbour inside one transaction: a registration earlier in the certificate list
   * counts. Registration, delegation: the staker is in D1's set. Registration, delegation,
   * unregistration: the staker joined the set and the unregistration cleared it, although D1 is
   * registered neither before nor after that transaction.
   */
  @Test
  void aRegistrationEarlierInTheSameTransactionCounts() {
    LedgerState joined = bootstrapLedger();
    apply(joined, regStake(STAKER));
    apply(joined, regDRep(D1), voteDeleg(STAKER, D1));
    assertEquals(Set.of(STAKER_CRED), joined.delegatorsOf(D1_CRED));
    assertFalse(joined.drepDelegationCleared(STAKER_CRED));

    LedgerState cleared = bootstrapLedger();
    apply(cleared, regStake(STAKER));
    apply(cleared, regDRep(D1), voteDeleg(STAKER, D1), unregDRep(D1));
    assertEquals(Set.of(), cleared.delegatorsOf(D1_CRED));
    assertTrue(
        cleared.drepDelegationCleared(STAKER_CRED),
        "the staker was in D1's set when D1 unregistered");
  }

  /**
   * From major 10 nothing changes. The rule refuses a delegation to an unregistered DRep there
   * ({@code Deleg.hs:223-229}), so a block the chain accepted names a registered one, and the index
   * does not ask its own record of the registrations: a state restored from a checkpoint that
   * predates that record must still move the staker.
   */
  @Test
  void fromMajorTenADelegationMovesTheStakerWithoutAskingTheRegistrationRecord() {
    LedgerState ledger = new LedgerState();
    ledger.seedDRepDelegationProtocolMajor(VoteDelegationState.POST_BOOTSTRAP_MAJOR);
    ledger.seedDRepDelegators(Map.of(D1_CRED, Set.of(STAKER_CRED)));
    assertTrue(ledger.drepDepositOf(D2_CRED).isEmpty(), "fixture: no registration recorded");

    apply(ledger, voteDeleg(STAKER, D2));

    assertEquals(Set.of(), ledger.delegatorsOf(D1_CRED));
    assertEquals(Set.of(STAKER_CRED), ledger.delegatorsOf(D2_CRED));
  }

  /** A ledger state whose DRep-delegation index is in the bootstrap phase (major 9). */
  private static LedgerState bootstrapLedger() {
    LedgerState ledger = new LedgerState();
    assertEquals(VoteDelegationState.CONWAY_GENESIS_MAJOR, ledger.drepDelegationProtocolMajor());
    return ledger;
  }

  /** Fold one transaction's certificates, decoded from their wire form, in certificate order. */
  private static void apply(LedgerState ledger, CborWriter... certificates) {
    ledger.applyStakeCerts(StakeDelegationCerts.decodeCertificates(reader(certs(certificates))));
  }

  /** One block of transactions, each a certificate array, inside an undo frame. */
  private static void block(LedgerState ledger, LedgerPoint point, byte[]... transactions) {
    ledger.beginBlock(point);
    for (byte[] certificates : transactions) {
      ledger.applyStakeCerts(StakeDelegationCerts.decodeCertificates(reader(certificates)));
    }
    ledger.commitBlock();
  }

  /**
   * Both indexes after folding {@code transactions} at major 9 and crossing into major 10, behind
   * the validator that judges a withdrawal at major 10: the account map answers whether an account
   * delegates, and {@link LedgerState}'s cleared set is read before it.
   */
  private static LedgerValidator majorTenValidatorAfter(byte[]... transactions) {
    LedgerState ledger = bootstrapLedger();
    VoteDelegationState accounts = VoteDelegationState.EMPTY;
    for (byte[] certificates : transactions) {
      ledger.applyStakeCerts(StakeDelegationCerts.decodeCertificates(reader(certificates)));
      accounts =
          accounts.applyAll(
              List.of(DelegationCerts.decodeCertificates(reader(certificates))),
              VoteDelegationState.CONWAY_GENESIS_MAJOR);
    }
    ledger.setDRepDelegationProtocolMajor(
        VoteDelegationState.POST_BOOTSTRAP_MAJOR, accounts.registeredDReps());
    VoteDelegationState migrated = accounts.migrateIntoProtocolVersion10();

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(FUNDS, UtxoEntry.ofCoin(COIN));
    LedgerValidator validator = new LedgerValidator(utxo, null, 0);
    validator.setProtocolMajor(VoteDelegationState.POST_BOOTSTRAP_MAJOR);
    validator.setRewardAccounts(zeroBalances(Set.of(STAKER_CRED)));
    validator.setDRepDelegations(staker -> migrated.delegationOf(staker).isPresent());
    validator.setDRepDelegatorIndex(
        new LedgerValidator.DRepDelegatorIndex() {
          @Override
          public Set<Credential> delegatorsOf(Credential drep) {
            return ledger.delegatorsOf(drep);
          }

          @Override
          public boolean cleared(Credential staker) {
            return ledger.drepDelegationCleared(staker);
          }
        });
    validator.setBlockEnforce(MonitoredRule.WITHDRAWALS_DELEGATED, true);
    return validator;
  }

  /** A transaction that spends {@link #FUNDS} and withdraws zero from {@code staker}'s account. */
  private static ConwayBlockBody.BlockTransaction withdrawalBy(byte[] staker) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(staker, 0, account, 1, 28);
    byte[] address = new byte[29];
    address[0] = 0x60;
    Transaction tx =
        new Transaction(
            filled(32, 0x12),
            List.of(FUNDS),
            List.of(new Transaction.Output(address, Transaction.Value.ada(COIN))),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(new Transaction.Withdrawal(account, 0)));
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(8, 0x12), new WitnessSet(List.of()), filled(4, 0x12), null, true);
  }

  private static RewardAccountView zeroBalances(Set<Credential> registered) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>();
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          queried.add(c);
          if (registered.contains(c)) {
            resolved.put(c, 0L);
          }
        }
        return new Accounts(queried, resolved, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L;
      }
    };
  }

  /** The wire form of one transaction's certificate array. */
  private static byte[] certs(CborWriter... certificates) {
    CborWriter w = new CborWriter().writeArrayHeader(certificates.length);
    for (CborWriter c : certificates) {
      w.writeEncoded(c.toByteArray());
    }
    return w.toByteArray();
  }

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  /** {@code reg_cert = (7, stake_credential, coin)}. */
  private static CborWriter regStake(byte[] staker) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(7);
    return credential(w, staker).writeUInt(2_000_000L);
  }

  /** {@code unreg_cert = (8, stake_credential, coin)}. */
  private static CborWriter unregStake(byte[] staker) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(8);
    return credential(w, staker).writeUInt(2_000_000L);
  }

  /** {@code vote_deleg_cert = (9, stake_credential, drep)}, to a key-hash DRep. */
  private static CborWriter voteDeleg(byte[] staker, byte[] drep) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(9);
    credential(w, staker);
    return credential(w, drep);
  }

  /** {@code reg_drep_cert = (16, drep_credential, coin, anchor / nil)}. */
  private static CborWriter regDRep(byte[] drep) {
    CborWriter w = new CborWriter().writeArrayHeader(4).writeUInt(16);
    return credential(w, drep).writeUInt(500_000_000L).writeNull();
  }

  /** {@code unreg_drep_cert = (17, drep_credential, coin)}. */
  private static CborWriter unregDRep(byte[] drep) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(17);
    return credential(w, drep).writeUInt(500_000_000L);
  }

  private static CborWriter credential(CborWriter w, byte[] keyHash) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(keyHash);
  }

  private static byte[] filled(int n, int b) {
    byte[] bytes = new byte[n];
    Arrays.fill(bytes, (byte) b);
    return bytes;
  }
}
