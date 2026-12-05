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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Block refunds require an extant registration at each certificate's position. */
final class BlockNonexistentDeregistrationRefundTest {
  private static final byte[] SEED = new byte[32];
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);
  private static final Credential KEY = Credential.keyHash(Blake2b.hash224(VKEY));
  private static final long DEPOSIT = 20;
  private static final long INPUT = 100;

  @Test
  void nonexistentStakeAndDRepCannotRefundEvenWithoutAdmissionArming() {
    for (boolean drep : List.of(false, true)) {
      Map<Transaction.Input, UtxoEntry> utxo = inputs();
      LedgerValidator validator = validator(utxo, CertState.EMPTY);
      ValidationException failure = assertThrows(ValidationException.class,
          () -> validator.applyBlockTransaction(block(1, deregistration(drep), DEPOSIT)));
      assertEquals(drep ? LedgerValidator.RegistrationRule.DREP_NOT_REGISTERED
          : LedgerValidator.RegistrationRule.STAKE_NOT_REGISTERED,
          LedgerValidator.RegistrationRule.of(failure).orElseThrow());
      assertEquals(2, utxo.size(), "rejection must not consume any input");
    }
  }

  @Test
  void repeatedStakeAndDRepDeregistrationsWithinTransactionAreRejected() {
    for (boolean drep : List.of(false, true)) {
      LedgerValidator validator = validator(inputs(), registered(drep));
      Cert deregistration = deregistration(drep);
      assertThrows(ValidationException.class, () -> validator.applyBlockTransaction(
          block(1, List.of(deregistration, deregistration), 2 * DEPOSIT, 0)));
    }
  }

  @Test
  void acceptedDeregistrationCannotBeRefundedAgainInNextTransaction() {
    for (boolean drep : List.of(false, true)) {
      Map<Transaction.Input, UtxoEntry> utxo = inputs();
      LedgerValidator validator = validator(utxo, registered(drep));
      validator.beginBlock();
      assertDoesNotThrow(() -> validator.applyBlockTransaction(
          block(1, deregistration(drep), DEPOSIT)));
      assertThrows(ValidationException.class, () -> validator.applyBlockTransaction(
          block(2, deregistration(drep), DEPOSIT)));
      assertTrue(utxo.containsKey(input(2)), "second rejection leaves its input untouched");
      validator.endBlock();
    }
  }

  @Test
  void certificateMembershipAdvancesEvenWithoutProtocolParameters() {
    for (boolean drep : List.of(false, true)) {
      LedgerValidator validator = new LedgerValidator(inputs());
      validator.setCertState(registered(drep));
      assertDoesNotThrow(() -> validator.applyBlockTransaction(
          block(1, deregistration(drep), DEPOSIT)));
      ValidationException failure = assertThrows(ValidationException.class,
          () -> validator.applyBlockTransaction(block(2, deregistration(drep), DEPOSIT)));
      assertEquals(drep ? LedgerValidator.RegistrationRule.DREP_NOT_REGISTERED
          : LedgerValidator.RegistrationRule.STAKE_NOT_REGISTERED,
          LedgerValidator.RegistrationRule.of(failure).orElseThrow());
    }
  }

  @Test
  void staleRewardViewCannotAuthorizeAnotherStakeRefund() {
    LedgerValidator validator = validator(inputs(), registered(false));
    validator.setRewardAccounts(new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        return new Accounts(Set.copyOf(credentials), Map.of(KEY, 0L), 0);
      }

      @Override
      public long accountsVersion() {
        return 0;
      }
    });
    assertDoesNotThrow(() -> validator.applyBlockTransaction(
        block(1, deregistration(false), DEPOSIT)));
    ValidationException failure = assertThrows(ValidationException.class,
        () -> validator.applyBlockTransaction(block(2, deregistration(false), DEPOSIT)));
    assertEquals(LedgerValidator.RegistrationRule.STAKE_NOT_REGISTERED,
        LedgerValidator.RegistrationRule.of(failure).orElseThrow());
  }

  @Test
  void sameTransactionRegistrationThenDeregistrationRemainsValid() {
    for (boolean drep : List.of(false, true)) {
      LedgerValidator validator = validator(inputs(), CertState.EMPTY);
      Cert registration = drep ? new Cert.RegDRep(KEY, DEPOSIT)
          : new Cert.RegStaking(KEY, OptionalLong.of(DEPOSIT));
      assertDoesNotThrow(() -> validator.applyBlockTransaction(
          block(1, List.of(registration, deregistration(drep)), DEPOSIT, DEPOSIT)));
    }
  }

  @Test
  void stakeRewardBalanceMustBeEmptyBeforeRefund() {
    LedgerValidator validator = validator(inputs(), registered(false));
    validator.pinAccounts(new RewardAccountView.Overlay(
        new RewardAccountView.Accounts(Set.of(KEY), Map.of(KEY, 7L), 0)));
    ValidationException failure = assertThrows(ValidationException.class,
        () -> validator.applyBlockTransaction(block(1, deregistration(false), DEPOSIT)));
    assertEquals(LedgerValidator.RegistrationRule.STAKE_NONZERO_BALANCE,
        LedgerValidator.RegistrationRule.of(failure).orElseThrow());
  }

  @Test
  void legacyTag1DeregistrationOfNonexistentCredentialRejectedOnBlockPath() {
    Cert legacy = new Cert.UnRegStaking(KEY, OptionalLong.empty());
    LedgerValidator validator = validator(inputs(), CertState.EMPTY);
    ValidationException failure = assertThrows(ValidationException.class,
        () -> validator.applyBlockTransaction(legacyBlock(1, legacy)));
    assertEquals(LedgerValidator.RegistrationRule.STAKE_NOT_REGISTERED,
        LedgerValidator.RegistrationRule.of(failure).orElseThrow());
  }

  @Test
  void legacyTag1RepeatedRefundsRejectedOnBlockPath() {
    Cert legacy = new Cert.UnRegStaking(KEY, OptionalLong.empty());
    LedgerValidator validator = validator(inputs(), registered(false));
    assertThrows(ValidationException.class, () -> validator.applyBlockTransaction(
        legacyBlock(1, List.of(legacy, legacy))));
  }

  @Test
  void legacyTag1AcceptedDeregistrationCannotBeRefundedAgainInNextTransaction() {
    Cert legacy = new Cert.UnRegStaking(KEY, OptionalLong.empty());
    Map<Transaction.Input, UtxoEntry> utxo = inputs();
    LedgerValidator validator = validator(utxo, registered(false));
    validator.beginBlock();
    assertDoesNotThrow(() -> validator.applyBlockTransaction(legacyBlock(1, legacy)));
    ValidationException failure = assertThrows(ValidationException.class,
        () -> validator.applyBlockTransaction(legacyBlock(2, legacy)));
    assertEquals(LedgerValidator.RegistrationRule.STAKE_NOT_REGISTERED,
        LedgerValidator.RegistrationRule.of(failure).orElseThrow());
    assertTrue(utxo.containsKey(input(2)), "second rejection leaves its input untouched");
    validator.endBlock();
  }

  @Test
  void legacyTag1StakeRewardBalanceMustBeEmptyBeforeRefund() {
    Cert legacy = new Cert.UnRegStaking(KEY, OptionalLong.empty());
    LedgerValidator validator = validator(inputs(), registered(false));
    validator.pinAccounts(new RewardAccountView.Overlay(
        new RewardAccountView.Accounts(Set.of(KEY), Map.of(KEY, 7L), 0)));
    ValidationException failure = assertThrows(ValidationException.class,
        () -> validator.applyBlockTransaction(legacyBlock(1, legacy)));
    assertEquals(LedgerValidator.RegistrationRule.STAKE_NONZERO_BALANCE,
        LedgerValidator.RegistrationRule.of(failure).orElseThrow());
  }

  @Test
  void explicitZeroRefundStillSkipsMembershipOnBlockPath() {
    Cert zero = new Cert.UnRegStaking(KEY, OptionalLong.of(0L));
    assertDoesNotThrow(() -> validator(inputs(), CertState.EMPTY).applyBlockTransaction(
        block(1, zero, 0)));
  }

  @Test
  void unwiredLegacyValidatorStillAcceptsSyntheticRefunds() {
    for (boolean drep : List.of(false, true)) {
      assertDoesNotThrow(() -> validator(inputs(), null).applyBlockTransaction(
          block(1, deregistration(drep), DEPOSIT)));
    }
  }

  private static LedgerValidator validator(Map<Transaction.Input, UtxoEntry> utxo, CertState state) {
    LedgerValidator validator = new LedgerValidator(utxo, new ProtocolParams(0, 0, DEPOSIT, 0));
    validator.setCertState(state);
    return validator;
  }

  private static CertState registered(boolean drep) {
    return new CertState(drep ? Map.of() : Map.of(KEY, DEPOSIT), Map.of(), Map.of(),
        drep ? Map.of(KEY, DEPOSIT) : Map.of(), Map.of());
  }

  private static Cert deregistration(boolean drep) {
    return drep ? new Cert.UnRegDRep(KEY, DEPOSIT)
        : new Cert.UnRegStaking(KEY, OptionalLong.of(DEPOSIT));
  }

  private static Transaction.Input input(int index) {
    byte[] hash = new byte[32];
    hash[0] = (byte) index;
    return new Transaction.Input(hash, 0);
  }

  private static Map<Transaction.Input, UtxoEntry> inputs() {
    return new HashMap<>(Map.of(input(1), UtxoEntry.ofCoin(INPUT), input(2), UtxoEntry.ofCoin(INPUT)));
  }

  private static ConwayBlockBody.BlockTransaction block(int index, Cert cert, long refund) {
    return block(index, List.of(cert), refund, 0);
  }

  /**
   * A block transaction carrying legacy tag-1 deregistrations (empty refund). The priced refund
   * is the keyDeposit parameter ({@code DEPOSIT}), credited by {@code shelleyDeregistrationRefunds}
   * rather than the declared (empty) coin, so the fee covers it while the declared summary stays
   * zero.
   */
  private static ConwayBlockBody.BlockTransaction legacyBlock(int index, Cert... certs) {
    return legacyBlock(index, List.of(certs));
  }

  private static ConwayBlockBody.BlockTransaction legacyBlock(int index, List<Cert> certs) {
    byte[] id = Blake2b.hash256(new byte[] {(byte) index});
    Transaction tx = new Transaction(id, List.of(input(index)), List.of(),
        INPUT + (long) DEPOSIT * certs.size(), 0, 0,
        // The wire decoder counts every tag-1 deregistration in the key-deregistration summary;
        // conservation prices the legacy refund from that count, not from a declared coin.
        new Certificates(0, certs.size(), false, 0, 0, certs));
    WitnessSet witnesses = new WitnessSet(
        List.of(new WitnessSet.VkeyWitness(VKEY, Ed25519.sign(SEED, id))));
    return new ConwayBlockBody.BlockTransaction(tx, new byte[0], witnesses, new byte[0], null, true);
  }

  private static ConwayBlockBody.BlockTransaction block(
      int index, List<Cert> certs, long refund, long deposit) {
    byte[] id = Blake2b.hash256(new byte[] {(byte) index});
    Transaction tx = new Transaction(id, List.of(input(index)), List.of(),
        INPUT + refund - deposit, 0, 0, new Certificates(0, 0, false, deposit, refund, certs));
    WitnessSet witnesses = new WitnessSet(
        List.of(new WitnessSet.VkeyWitness(VKEY, Ed25519.sign(SEED, id))));
    return new ConwayBlockBody.BlockTransaction(tx, new byte[0], witnesses, new byte[0], null, true);
  }
}
