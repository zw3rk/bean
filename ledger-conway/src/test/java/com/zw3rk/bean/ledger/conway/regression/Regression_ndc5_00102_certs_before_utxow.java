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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * NDC-5 / O1 (vectors 00102, 00103): {@link LedgerValidator#applyTransaction} reports a CERTS or
 * GOV failure before a UTXOW (witness) failure, the order of cardano-ledger's {@code LEDGER} rule
 * (reference-script cap, withdrawals-delegated, CERTS, GOV, then UTXOW unconditionally; {@code
 * Conway/Rules/Ledger.hs} :380-:445 at {@code a8202cd7f3}, :394-:459 at {@code
 * cardano-ledger-conway-1.22.1.0}).
 *
 * <p>The reorder is a pure move: every one of these rules is a read that runs before {@code
 * spendAndProduce}, so a transaction with one defect is rejected exactly as before and a
 * transaction with two names the LEDGER-first one. The (-) tests pin both halves: each defect alone
 * keeps its own failure (so neither rule was dropped), and the honest transaction still applies.
 * Before the reorder the (+) tests reported {@code MissingSignatories}.
 */
final class Regression_ndc5_00102_certs_before_utxow {

  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long GOV_DEPOSIT = 100_000_000_000L;

  private static final ProtocolParams PP =
      new ProtocolParams(0, 0, KEY_DEPOSIT, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, GOV_DEPOSIT);

  private static final byte[] KEY_HASH = filled(28, 0x55);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(coin));
  }

  /** A validator over one input locked by a key that the (empty) witness set never witnesses. */
  private static LedgerValidator validatorWithUnwitnessedKeyInput(
      Transaction.Input spent, long coin, boolean wireCertState) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, new UtxoEntry(coin, new Credential(false, KEY_HASH), MultiAsset.EMPTY));
    LedgerValidator v = new LedgerValidator(utxo, PP, 0);
    if (wireCertState) {
      v.setCertState(CertState.EMPTY);
    }
    return v;
  }

  private static Transaction certTx(
      int seed, Transaction.Input spent, long out, long fee, Certificates certs) {
    return new Transaction(
        Blake2b.hash256(new byte[] {(byte) 0xA2, (byte) seed}),
        List.of(spent),
        List.of(output(out)),
        fee,
        0,
        0,
        certs);
  }

  private static Certificates registration(long declaredDeposit) {
    return new Certificates(
        0,
        0,
        false,
        declaredDeposit,
        0,
        List.of(
            new Cert.RegStaking(
                Credential.keyHash(filled(28, 0x11)), OptionalLong.of(declaredDeposit))));
  }

  private static Transaction proposalTx(int seed, Transaction.Input spent, long deposit) {
    byte[] rewardAccount = filled(29, 0x00);
    rewardAccount[0] = (byte) 0xE0; // a key account address, testnet (network bit 0)
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            deposit, rewardAccount, new Governance.GovAction.InfoAction());
    return new Transaction(
        Blake2b.hash256(new byte[] {(byte) 0xA3, (byte) seed}),
        List.of(spent),
        List.of(output(1_000_000L)),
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
        List.of(),
        List.of(),
        true,
        new Governance.TxGovernance(List.of(proposal), Map.of()));
  }

  private static ConwayApplyTxErr structured(ValidationException e) {
    return e.structuredError().orElseThrow(() -> new AssertionError("no structured error: " + e));
  }

  // ---- CERTS before UTXOW ----------------------------------------------------------------------

  @Test
  @DisplayName(
      "(+) wrong registration deposit and a missing key witness: the deposit is named first")
  void certDepositIsReportedBeforeAMissingWitness() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    // in 11 == out 10 + fee 1 + declared deposit 0: conservation would hold, so the two defects are
    // the deposit (CERTS) and the absent witness (UTXOW).
    Transaction tx = certTx(1, spent, 10_000_000, 1_000_000, registration(0));
    ValidationException failure =
        assertThrows(
            ValidationException.class,
            () ->
                validatorWithUnwitnessedKeyInput(spent, 11_000_000, true)
                    .applyTransaction(tx, new WitnessSet(List.of())));
    ConwayApplyTxErr.DelegDepositMismatch mismatch =
        assertInstanceOf(ConwayApplyTxErr.DelegDepositMismatch.class, structured(failure));
    assertEquals(0, mismatch.provided());
    assertEquals(KEY_DEPOSIT, mismatch.expected());
  }

  @Test
  @DisplayName("(-) a missing key witness alone is still MissingSignatories")
  void aMissingWitnessAloneIsStillReported() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x02), 0);
    Transaction tx = certTx(2, spent, 10_000_000, 1_000_000, registration(KEY_DEPOSIT));
    ValidationException failure =
        assertThrows(
            ValidationException.class,
            () ->
                validatorWithUnwitnessedKeyInput(spent, 13_000_000, true)
                    .applyTransaction(tx, new WitnessSet(List.of())));
    ConwayApplyTxErr.MissingSignatories missing =
        assertInstanceOf(ConwayApplyTxErr.MissingSignatories.class, structured(failure));
    assertEquals(1, missing.keyHashes().size());
    assertArrayEquals(KEY_HASH, missing.keyHashes().get(0));
  }

  @Test
  @DisplayName("(-) a wrong registration deposit alone is still DelegDepositMismatch")
  void aWrongDepositAloneIsStillReported() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x03), 0);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(11_000_000L)); // no payment credential: nothing to witness
    LedgerValidator v = new LedgerValidator(utxo, PP, 0);
    v.setCertState(CertState.EMPTY);
    Transaction tx = certTx(3, spent, 10_000_000, 1_000_000, registration(0));
    ValidationException failure =
        assertThrows(
            ValidationException.class, () -> v.applyTransaction(tx, new WitnessSet(List.of())));
    assertInstanceOf(ConwayApplyTxErr.DelegDepositMismatch.class, structured(failure));
  }

  @Test
  @DisplayName("(-) an honest registration with nothing to witness still applies")
  void anHonestRegistrationStillApplies() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x04), 0);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(13_000_000L));
    LedgerValidator v = new LedgerValidator(utxo, PP, 0);
    v.setCertState(CertState.EMPTY);
    Transaction tx = certTx(4, spent, 10_000_000, 1_000_000, registration(KEY_DEPOSIT));
    assertDoesNotThrow(() -> v.applyTransaction(tx, new WitnessSet(List.of())));
  }

  // ---- GOV before UTXOW ------------------------------------------------------------------------

  @Test
  @DisplayName("(+) wrong proposal deposit and a missing key witness: the deposit is named first")
  void proposalDepositIsReportedBeforeAMissingWitness() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x05), 0);
    // input 1_000_001 = output 1_000_000 + proposal deposit 1: conserves against the declared coin.
    Transaction tx = proposalTx(5, spent, 1);
    ValidationException failure =
        assertThrows(
            ValidationException.class,
            () ->
                validatorWithUnwitnessedKeyInput(spent, 1_000_001, false)
                    .applyTransaction(tx, new WitnessSet(List.of())));
    ConwayApplyTxErr.GovernanceProposalDepositMismatch mismatch =
        assertInstanceOf(
            ConwayApplyTxErr.GovernanceProposalDepositMismatch.class, structured(failure));
    assertEquals(1, mismatch.provided());
    assertEquals(GOV_DEPOSIT, mismatch.required());
  }

  @Test
  @DisplayName("(-) a correct proposal deposit with a missing key witness is MissingSignatories")
  void aMissingWitnessUnderAGoodProposalIsStillReported() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x06), 0);
    Transaction tx = proposalTx(6, spent, GOV_DEPOSIT);
    ValidationException failure =
        assertThrows(
            ValidationException.class,
            () ->
                validatorWithUnwitnessedKeyInput(spent, 1_000_000L + GOV_DEPOSIT, false)
                    .applyTransaction(tx, new WitnessSet(List.of())));
    assertInstanceOf(ConwayApplyTxErr.MissingSignatories.class, structured(failure));
  }
}
