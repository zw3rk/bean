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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * E9: a Shelley deregistration (certificate tag 1, no refund coin) refunds the deposit its account
 * recorded, not the {@code keyDeposit} parameter of the day.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:633-660} ({@code
 * shelleyTotalRefundsTxCerts}, which Conway's {@code conwayTotalRefundsTxCerts} calls for the stake
 * certificates, {@code eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:884-893}): walking the
 * certificates in order, a deregistration of a credential this transaction registered refunds
 * {@code ppKeyDeposit}; otherwise it refunds {@code lookupDeposit cred}, the deposit the account
 * holds; {@code lookupUnRegStakeTxCert} matches tag 1 and tag 8 alike. The relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same fold ({@code Shelley/TxCert.hs:629-656}).
 *
 * <p>bean's conservation credited {@code keyDeposit} once per tag-1 deregistration. Once the
 * parameter differs from what an account deposited, it refused the deregistration the chain accepts
 * and accepted one balanced at the new parameter.
 */
final class Regression_e9_shelley_deregistration_refunds_the_recorded_deposit {

  private static final long SLOT = 500L * 86_400 + 17;
  private static final long FUNDED = 10_000_000L;

  /** What the account deposited when it registered. */
  private static final long RECORDED = 2_000_000L;

  /** The {@code keyDeposit} parameter today, after a parameter change. */
  private static final long KEY_DEPOSIT = 3_000_000L;

  private static final Transaction.Input SPENT = input(0x01);
  private static final Credential STAKE = Credential.keyHash(filled(28, 0x33));

  private static final Cert REGISTER = new Cert.RegStaking(STAKE, OptionalLong.empty()); // tag 0
  private static final Cert DEREGISTER = new Cert.UnRegStaking(STAKE, OptionalLong.empty()); // 1

  private static CertState registeredWith(long deposit) {
    return CertState.EMPTY.registerStakeKey(STAKE, deposit);
  }

  // ---- the defect ---------------------------------------------------------------------------

  /** (−→+) Balanced at the recorded deposit: the chain accepts it, so bean must. */
  @Test
  void aDeregistrationBalancedAtTheRecordedDepositIsAccepted() {
    Transaction tx = tx(FUNDED + RECORDED, 0, 1, DEREGISTER);

    LedgerValidator admitting = validator(registeredWith(RECORDED));
    assertDoesNotThrow(() -> admitting.applyTransaction(tx, new WitnessSet(List.of())));
    assertFalse(admitting.contains(SPENT), "the deregistration is admitted");

    LedgerValidator followed = validator(registeredWith(RECORDED));
    assertDoesNotThrow(() -> followed.applyBlockTransaction(blockTx(tx), SLOT));
    assertFalse(followed.contains(SPENT), "the deregistration is applied");
  }

  /** (−) Balanced at today's parameter: more than the account holds, so value is not conserved. */
  @Test
  void aDeregistrationBalancedAtTheParameterIsRefused() {
    Transaction tx = tx(FUNDED + KEY_DEPOSIT, 0, 1, DEREGISTER);

    LedgerValidator admitting = validator(registeredWith(RECORDED));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> admitting.applyTransaction(tx, new WitnessSet(List.of())));
    assertInstanceOf(
        ConwayApplyTxErr.ValueNotConserved.class,
        refused.structuredError().orElse(null),
        refused.getMessage());
    assertTrue(admitting.contains(SPENT), "a refused deregistration spends nothing");

    LedgerValidator followed = validator(registeredWith(RECORDED));
    assertThrows(
        ValidationException.class, () -> followed.applyBlockTransaction(blockTx(tx), SLOT));
    assertTrue(followed.contains(SPENT), "a refused deregistration spends nothing");
  }

  /**
   * (−→+) Certificates are priced in order: deregister the old account (its recorded deposit),
   * register again (today's parameter), deregister that (today's parameter).
   */
  @Test
  void eachDeregistrationRefundsWhatItsOwnRegistrationPaid() {
    // consumed = FUNDED + RECORDED + KEY_DEPOSIT, produced = output + KEY_DEPOSIT
    Transaction tx = tx(FUNDED + RECORDED, 1, 2, DEREGISTER, REGISTER, DEREGISTER);
    LedgerValidator followed = validator(registeredWith(RECORDED));
    assertDoesNotThrow(() -> followed.applyBlockTransaction(blockTx(tx), SLOT));
    assertFalse(followed.contains(SPENT));
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) The parameter never changed: the recorded deposit is the parameter. */
  @Test
  void aDeregistrationWhoseRecordedDepositIsTheParameterIsAccepted() {
    Transaction tx = tx(FUNDED + KEY_DEPOSIT, 0, 1, DEREGISTER);
    LedgerValidator admitting = validator(registeredWith(KEY_DEPOSIT));
    assertDoesNotThrow(() -> admitting.applyTransaction(tx, new WitnessSet(List.of())));
    LedgerValidator followed = validator(registeredWith(KEY_DEPOSIT));
    assertDoesNotThrow(() -> followed.applyBlockTransaction(blockTx(tx), SLOT));
  }

  /** (+) Registered and deregistered by the same transaction: the parameter, both ways. */
  @Test
  void aRegistrationAndItsDeregistrationInOneTransactionCancel() {
    Transaction tx = tx(FUNDED, 1, 1, REGISTER, DEREGISTER);
    LedgerValidator admitting = validator(CertState.EMPTY);
    assertDoesNotThrow(() -> admitting.applyTransaction(tx, new WitnessSet(List.of())));
    LedgerValidator followed = validator(CertState.EMPTY);
    assertDoesNotThrow(() -> followed.applyBlockTransaction(blockTx(tx), SLOT));
  }

  /**
   * (+) What is not known is priced at the parameter, as before: an account whose deposit the state
   * cannot name, and a validator with no certificate state.
   */
  @Test
  void anUnknownDepositIsPricedAtTheParameter() {
    Transaction tx = tx(FUNDED + KEY_DEPOSIT, 0, 1, DEREGISTER);
    LedgerValidator unknown = validator(registeredWith(CertState.DEPOSIT_UNKNOWN));
    assertDoesNotThrow(() -> unknown.applyBlockTransaction(blockTx(tx), SLOT));
    LedgerValidator unwired = validator(null);
    assertDoesNotThrow(() -> unwired.applyBlockTransaction(blockTx(tx), SLOT));
  }

  /** (+) A certificate summary that lists no certificates counts at the parameter, as before. */
  @Test
  void aSummaryWithoutItsCertificatesIsPricedAtTheParameter() {
    Transaction tx = tx(FUNDED + KEY_DEPOSIT, 0, 1);
    LedgerValidator followed = validator(registeredWith(RECORDED));
    assertDoesNotThrow(() -> followed.applyBlockTransaction(blockTx(tx), SLOT));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static LedgerValidator validator(CertState certState) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    LedgerValidator validator =
        new LedgerValidator(utxo, new ProtocolParams(0, 0, KEY_DEPOSIT, 0), 1);
    if (certState != null) {
      validator.setCertState(certState);
    }
    validator.setEpochOfSlot(slot -> slot / 86_400);
    return validator;
  }

  /** One input of {@link #FUNDED}, one output of {@code out}, no fee, and the certificates. */
  private static Transaction tx(long out, int registrations, int deregistrations, Cert... certs) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x55);
    address[0] = (byte) 0x61; // enterprise, key payment, mainnet
    return new Transaction(
        filled(32, 0x5A),
        List.of(SPENT),
        List.of(new Transaction.Output(address, Transaction.Value.ada(out))),
        0,
        0,
        0,
        new Certificates(registrations, deregistrations, false, 0, 0, List.of(certs)));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
