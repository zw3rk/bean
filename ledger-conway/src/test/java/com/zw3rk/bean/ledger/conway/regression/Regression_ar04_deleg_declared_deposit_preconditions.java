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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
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
 * Regression (BEAN-AR-20260818-04): value conservation consumed the deposit and refund coins a
 * transaction <em>declares on the wire</em> without ever checking them against the protocol
 * parameter, so a transaction the chain rejects balanced exactly in bean and was admitted by bean's
 * own mempool verdict.
 *
 * <p><b>Upstream, at bean's pinned cardano-ledger revision</b> {@code
 * 9edd1c664054803348e5f9edfa13529e4e844284} (2026-07-05 — the deployed Musashi ledger, {@code
 * LeiosSpecPin.LEDGER_COMMIT}), {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs}:
 *
 * <pre>
 *   199  checkDepositAgainstPParams deposit =
 *   200    deposit
 *   201      == ppKeyDeposit
 *   202        ?! ... DepositIncorrectDELEG Mismatch{mismatchSupplied = deposit,
 *                                                    mismatchExpected = ppKeyDeposit}
 *   233  ConwayRegCert stakeCred sMayDeposit -> do
 *   234    forM_ sMayDeposit checkDepositAgainstPParams
 *   293  ConwayRegDelegCert stakeCred delegatee deposit -> do
 *   294    checkDepositAgainstPParams deposit
 * </pre>
 *
 * and for the refund side, an account registered by an earlier certificate of the <em>same</em>
 * transaction records exactly {@code ppKeyDeposit} ({@code Deleg.hs:239}, {@code :301} —
 * {@code registerConwayAccount stakeCred ppKeyDepositCompact}), which {@code checkInvalidRefund}
 * ({@code Deleg.hs:242-259}) then compares the declared refund against:
 *
 * <pre>
 *   247  let expectedRefund = fromCompact $ accountState ^. depositAccountStateL
 *   248  guard (suppliedRefund /= expectedRefund)
 *   253  injectFailure (RefundIncorrectDELEG Mismatch{...})
 * </pre>
 *
 * <p>The produced side of upstream conservation is likewise {@code numKeys <×> ppKeyDeposit} over
 * every registration certificate ({@code eras/shelley/impl/.../TxCert.hs:617-624}
 * {@code shelleyTotalDepositsTxCerts}), never the declared coin — so enforcing the equality is
 * exactly what makes bean's {@code explicitDeposits} sum equal upstream's.
 *
 * <p><b>Deliberately NOT covered here</b> (see the report): the registration-membership arms
 * ({@code StakeKeyRegisteredDELEG} / {@code StakeKeyNotRegisteredDELEG}) and the cross-transaction
 * "refund == the deposit actually recorded" arm both need a complete registered-account population
 * with its recorded deposits. bean's production projection supplies neither — {@code
 * LedgerStateTracker.validationCertState} stores {@code 0L} membership markers and an empty DRep map,
 * and the registered set itself is provably incomplete after a snapshot bootstrap (pinned by {@code
 * Regression_156_sigma7_bootstrap_registration_set_incomplete}). Guessing them would false-reject
 * chain-valid transactions.
 */
final class Regression_ar04_deleg_declared_deposit_preconditions {

  private static final long KEY_DEPOSIT = 2_000_000L; // the mainnet stake-key deposit
  private static final ProtocolParams PP = new ProtocolParams(0, 0, KEY_DEPOSIT, 0, 0, 0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential cred(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(coin));
  }

  private static Map<Transaction.Input, UtxoEntry> utxoWith(Transaction.Input input, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, UtxoEntry.ofCoin(coin));
    return utxo;
  }

  /** A validator over one funded input, with pparams and an empty (wired) certificate state. */
  private static LedgerValidator validator(Transaction.Input spent, long coin) {
    LedgerValidator v = new LedgerValidator(utxoWith(spent, coin), PP);
    v.setCertState(CertState.EMPTY);
    return v;
  }

  private static Transaction tx(int seed, Transaction.Input spent, long out, Certificates certs) {
    return new Transaction(
        Blake2b.hash256(new byte[] {4, (byte) seed}),
        List.of(spent),
        List.of(output(out)),
        1_000_000,
        0,
        0,
        certs);
  }

  /**
   * (−) A {@code reg_cert} (tag 7) declaring a deposit of ZERO. bean's conservation credited the
   * declared coin to the produced side, so {@code in == out + fee} balanced with no deposit at all
   * and the transaction was accepted; upstream charges {@code ppKeyDeposit} unconditionally and also
   * fails {@code DepositIncorrectDELEG}. This is the accept-invalid arm.
   */
  @Test
  void aRegistrationDeclaringNoDepositIsRejected() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    Certificates certs =
        new Certificates(
            0, 0, false, 0, 0, List.of(new Cert.RegStaking(cred(0x11), OptionalLong.of(0))));
    // in 11 == out 10 + fee 1 + declared deposit 0: conserves against the DECLARED coin.
    Transaction t = tx(1, spent, 10_000_000, certs);

    ValidationException failure =
        assertThrows(
            ValidationException.class,
            () -> validator(spent, 11_000_000).applyTransaction(t, new WitnessSet(List.of())),
            "a registration declaring a deposit != keyDeposit is DepositIncorrectDELEG upstream");
    ConwayApplyTxErr.DelegDepositMismatch mismatch =
        assertInstanceOf(
            ConwayApplyTxErr.DelegDepositMismatch.class, failure.structuredError().orElse(null));
    assertEquals(0, mismatch.provided(), "the declared deposit is reported verbatim");
    assertEquals(KEY_DEPOSIT, mismatch.expected(), "against the protocol parameter");
  }

  /**
   * (−) The same shape one step subtler: a deposit declared LARGER than the parameter. Conservation
   * alone cannot catch it either — the transaction simply funds the inflated figure — but upstream
   * demands exact equality.
   */
  @Test
  void aRegistrationDeclaringTooLargeADepositIsRejected() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x02), 0);
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            3 * KEY_DEPOSIT,
            0,
            List.of(new Cert.RegStaking(cred(0x12), OptionalLong.of(3 * KEY_DEPOSIT))));
    // in 17 == out 10 + fee 1 + declared deposit 6.
    Transaction t = tx(2, spent, 10_000_000, certs);

    assertThrows(
        ValidationException.class,
        () -> validator(spent, 17_000_000).applyTransaction(t, new WitnessSet(List.of())),
        "an over-declared registration deposit is DepositIncorrectDELEG upstream");
  }

  /** (+) The honest registration — deposit == keyDeposit, funded — still applies. */
  @Test
  void aRegistrationDeclaringExactlyKeyDepositIsAccepted() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x03), 0);
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            KEY_DEPOSIT,
            0,
            List.of(new Cert.RegStaking(cred(0x13), OptionalLong.of(KEY_DEPOSIT))));
    // in 13 == out 10 + fee 1 + deposit 2.
    Transaction t = tx(3, spent, 10_000_000, certs);

    assertDoesNotThrow(
        () -> validator(spent, 13_000_000).applyTransaction(t, new WitnessSet(List.of())),
        "the declared deposit equals keyDeposit — nothing to reject");
  }

  /**
   * (−) {@code stake_reg_deleg} (tags 11/12/13) carries a mandatory deposit; upstream checks it
   * unconditionally ({@code Deleg.hs:294}).
   */
  @Test
  void aRegisterAndDelegateDeclaringTheWrongDepositIsRejected() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x04), 0);
    Cert.Delegatee target = new Cert.Delegatee.Stake(filled(28, 0xA1));
    Certificates certs =
        new Certificates(
            0, 0, false, 1, 0, List.of(new Cert.RegDeleg(cred(0x14), target, 1)));
    Transaction t = tx(4, spent, 10_000_000, certs);

    assertThrows(
        ValidationException.class,
        () -> validator(spent, 11_000_001).applyTransaction(t, new WitnessSet(List.of())),
        "a reg-deleg deposit != keyDeposit is DepositIncorrectDELEG upstream");
  }

  /** (+) The same certificate declaring the parameter value applies. */
  @Test
  void aRegisterAndDelegateDeclaringKeyDepositIsAccepted() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x05), 0);
    Cert.Delegatee target = new Cert.Delegatee.Stake(filled(28, 0xA1));
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            KEY_DEPOSIT,
            0,
            List.of(new Cert.RegDeleg(cred(0x15), target, KEY_DEPOSIT)));
    Transaction t = tx(5, spent, 10_000_000, certs);

    assertDoesNotThrow(
        () -> validator(spent, 13_000_000).applyTransaction(t, new WitnessSet(List.of())),
        "reg-deleg paying exactly keyDeposit is chain-valid");
  }

  /**
   * (−) The money-minting shape: register a credential and immediately deregister it in the SAME
   * transaction, declaring a refund ten times the deposit. Upstream compares the declared refund
   * against the deposit that very transaction recorded — {@code ppKeyDeposit} — and fails {@code
   * RefundIncorrectDELEG}; bean credited the declared 20 ADA to the consumed side, so the transaction
   * balanced while creating 18 ADA out of nothing.
   */
  @Test
  void anInTxRegisterThenDeregisterMustRefundExactlyTheRecordedDeposit() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x06), 0);
    Credential c = cred(0x16);
    long inflated = 10 * KEY_DEPOSIT;
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            KEY_DEPOSIT,
            inflated,
            List.of(
                new Cert.RegStaking(c, OptionalLong.of(KEY_DEPOSIT)),
                new Cert.UnRegStaking(c, OptionalLong.of(inflated))));
    // in 11 + declared refund 20 == out 28 + fee 1 + deposit 2: balances on the DECLARED refund.
    Transaction t = tx(6, spent, 28_000_000, certs);

    assertThrows(
        ValidationException.class,
        () -> validator(spent, 11_000_000).applyTransaction(t, new WitnessSet(List.of())),
        "an in-tx refund != the deposit that tx recorded is RefundIncorrectDELEG upstream");
  }

  /**
   * (+) The honest register-then-deregister round trip in one transaction: deposit and refund both
   * {@code keyDeposit}, so they cancel and the transaction is a plain payment.
   */
  @Test
  void anInTxRegisterThenDeregisterRefundingTheDepositIsAccepted() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x07), 0);
    Credential c = cred(0x17);
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            KEY_DEPOSIT,
            KEY_DEPOSIT,
            List.of(
                new Cert.RegStaking(c, OptionalLong.of(KEY_DEPOSIT)),
                new Cert.UnRegStaking(c, OptionalLong.of(KEY_DEPOSIT))));
    // in 11 + refund 2 == out 10 + fee 1 + deposit 2.
    Transaction t = tx(7, spent, 10_000_000, certs);

    assertDoesNotThrow(
        () -> validator(spent, 11_000_000).applyTransaction(t, new WitnessSet(List.of())),
        "deposit and refund both keyDeposit — the round trip cancels");
  }

  /**
   * (+) A deregistration of a credential registered by some EARLIER transaction, declaring the
   * ordinary refund, still applies: there is no in-tx registration for the same-tx equality arm to
   * compare against, and the credential is absent from the (empty) certificate state, so nothing
   * here second-guesses a well-formed refund.
   *
   * <p>This test originally declared {@code 7 * KEY_DEPOSIT} to pin "the cross-tx arm is entirely
   * unenforced". That posture was the L-REFUND defect: an unbounded cross-transaction refund is
   * credited verbatim by value conservation, so the transaction balanced and bean minted 12 ADA out
   * of nothing. The magnitude is now {@code KEY_DEPOSIT} (owner-approved), which keeps what this
   * test is actually for — a cross-tx deregistration is not rejected merely for being cross-tx —
   * while no longer asserting that a counterfeit refund is admitted. The rejection of an
   * over-declared cross-tx refund is pinned by {@code
   * Regression_l_refund_unbounded_cross_tx_refund}.
   */
  @Test
  void aCrossTxDeregistrationRefundIsNotSecondGuessed() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x08), 0);
    Credential c = cred(0x18);
    long declared = KEY_DEPOSIT; // the ordinary refund; no in-tx registration to compare to
    Certificates certs =
        new Certificates(
            0, 0, false, 0, declared, List.of(new Cert.UnRegStaking(c, OptionalLong.of(declared))));
    // in 11 + refund 2 == out 12 + fee 1.
    Transaction t = tx(8, spent, 12_000_000, certs);

    assertDoesNotThrow(
        () -> validator(spent, 11_000_000).applyTransaction(t, new WitnessSet(List.of())),
        "a well-formed cross-tx deregistration is not rejected for being cross-tx");
  }

  /**
   * (+) Without protocol parameters there is nothing to compare against, so the tool/test posture is
   * unchanged — exactly how the existing key-deposit accounting and the governance-deposit check are
   * already gated.
   */
  @Test
  void withoutProtocolParametersNothingIsRejected() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x09), 0);
    Certificates certs =
        new Certificates(
            0, 0, false, 0, 0, List.of(new Cert.RegStaking(cred(0x19), OptionalLong.of(0))));
    Transaction t = tx(9, spent, 10_000_000, certs);

    LedgerValidator v = new LedgerValidator(utxoWith(spent, 11_000_000));
    assertDoesNotThrow(
        () -> v.applyTransaction(t, new WitnessSet(List.of())),
        "no pparams ⇒ no deposit equality to enforce (unchanged behaviour)");
  }
}
