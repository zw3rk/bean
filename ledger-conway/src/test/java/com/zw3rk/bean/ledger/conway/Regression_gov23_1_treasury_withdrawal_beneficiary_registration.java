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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * GOV23-1: outside the Conway bootstrap phase a {@code TreasuryWithdrawals} action is rejected when
 * a beneficiary account it pays is not a registered stake account ({@code
 * TreasuryWithdrawalReturnAccountsDoNotExist}).
 *
 * <p>Upstream cardano-ledger {@code Gov.hs:509-520} judges every withdrawal target the way it
 * judges the deposit-return account ({@code ProposalReturnAccountDoesNotExist}): the target must be
 * an account address whose stake credential is registered after the transaction's certificates.
 * bean checked only the return account, so a post-bootstrap proposal with a registered return
 * account and an unregistered beneficiary was accepted. The ({@code -}) tests table such a proposal
 * (with the beneficiary never registered, and with the beneficiary deregistered by a certificate of
 * the same transaction) and assert the rejection names {@code
 * TreasuryWithdrawalReturnAccountsDoNotExist}. The ({@code +}) tests cover the valid neighbours:
 * the same transaction registers the beneficiary, the beneficiary is pre-registered, the bootstrap
 * phase (protocol major 9) does not judge, and {@link CertStateSource#credentialsFor} projects the
 * beneficiary credential.
 */
final class Regression_gov23_1_treasury_withdrawal_beneficiary_registration {

  private static final byte[] SEED = filled(32, 0x42);
  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final long INPUT = 5_000_000L;

  /** Fee/minima off; keyDeposit set so same-transaction registration folds. */
  private static final ProtocolParams PP = new ProtocolParams(0, 0, KEY_DEPOSIT, 0, 0, 0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A 29-byte testnet account address (header {@code e0}) naming {@code hash}. */
  private static byte[] account(byte[] hash) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(hash, 0, account, 1, 28);
    return account;
  }

  private static Credential cred(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static WitnessSet witnessFor(byte[] txId) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    return new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))));
  }

  private static Map<Transaction.Input, UtxoEntry> utxoWith(Transaction.Input input, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, UtxoEntry.ofCoin(coin));
    return utxo;
  }

  private static Governance.GovAction.TreasuryWithdrawals withdrawals(byte[] beneficiary) {
    return new Governance.GovAction.TreasuryWithdrawals(List.of(beneficiary), 1_000_000L);
  }

  private static Transaction txWithProposal(
      byte[] txId, Transaction.Input spent, long out, Certificates certs, byte[] beneficiary) {
    return txCarrying(
        txId,
        spent,
        out,
        certs,
        new Governance.ProposalProcedure(0, account(filled(28, 0x10)), withdrawals(beneficiary)));
  }

  /**
   * As {@link #txWithProposal}, with a fully typed procedure (per-account coins and an anchor), so
   * a refusal's envelope can carry it (review N3-1).
   */
  private static Transaction txWithFullProposal(
      byte[] txId, Transaction.Input spent, long out, Certificates certs, byte[] beneficiary) {
    return txCarrying(
        txId,
        spent,
        out,
        certs,
        new Governance.ProposalProcedure(
            0,
            account(filled(28, 0x10)),
            new Governance.GovAction.TreasuryWithdrawals(
                List.of(beneficiary), List.of(1_000_000L), 1_000_000L, java.util.Optional.empty()),
            java.util.Optional.of(new Cert.Anchor("https://a.example", filled(32, 0x09)))));
  }

  private static Transaction txCarrying(
      byte[] txId,
      Transaction.Input spent,
      long out,
      Certificates certs,
      Governance.ProposalProcedure proposal) {
    return new Transaction(
        txId,
        List.of(spent),
        List.of(new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(out))),
        0,
        0,
        0,
        certs,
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
        new Governance.TxGovernance(List.of(proposal), Map.of()),
        false);
  }

  private static LedgerValidator validator(
      Transaction.Input spent, long coin, CertState certState, int protocolMajor) {
    LedgerValidator v = new LedgerValidator(utxoWith(spent, coin), PP);
    v.setProtocolMajor(protocolMajor);
    v.setCertState(certState);
    return v;
  }

  // ---- (-) -------------------------------------------------------------------------------

  /**
   * (−) Post-bootstrap a proposal whose beneficiary was never registered is rejected with {@code
   * TreasuryWithdrawalReturnAccountsDoNotExist}, even though the return account is registered.
   */
  @Test
  void unregisteredBeneficiaryIsRejectedPostBootstrap() {
    byte[] beneficiary = account(filled(28, 0x21));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x23, 0x01});
    Transaction tx = txWithProposal(txId, spent, INPUT, Certificates.NONE, beneficiary);
    CertState certState =
        CertState.EMPTY.registerStakeKey(Credential.keyHash(filled(28, 0x10)), KEY_DEPOSIT);

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator(spent, INPUT, certState, 10).applyTransaction(tx, witnessFor(txId)));
    assertTrue(
        refused.getMessage().contains("TreasuryWithdrawalReturnAccountsDoNotExist"),
        "the rejection names the failure, was: " + refused.getMessage());
  }

  /**
   * (−) A beneficiary the same transaction deregisters is unregistered after the certificates, so
   * the proposal is rejected the same way.
   */
  @Test
  void deregisteredBeneficiaryIsRejectedPostBootstrap() {
    Credential beneficiaryCred = cred(0x21);
    byte[] beneficiary = account(filled(28, 0x21));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x02), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x23, 0x02});
    Certificates certs =
        new Certificates(
            0,
            1,
            false,
            0,
            0,
            List.of(new Cert.UnRegStaking(beneficiaryCred, OptionalLong.of(KEY_DEPOSIT))));
    // in 5 + refund 2 == out 7: it balances, so conservation cannot refuse it.
    Transaction tx = txWithProposal(txId, spent, INPUT + KEY_DEPOSIT, certs, beneficiary);
    CertState certState =
        CertState.EMPTY
            .registerStakeKey(Credential.keyHash(filled(28, 0x10)), KEY_DEPOSIT)
            .registerStakeKey(beneficiaryCred, KEY_DEPOSIT);

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator(spent, INPUT, certState, 10).applyTransaction(tx, witnessFor(txId)));
    assertTrue(
        refused.getMessage().contains("TreasuryWithdrawalReturnAccountsDoNotExist"),
        "the rejection names the failure, was: " + refused.getMessage());
  }

  // ---- (+) -------------------------------------------------------------------------------

  /** (+) The same transaction registers the beneficiary, so the proposal is accepted. */
  @Test
  void sameTransactionRegistrationIsAccepted() {
    Credential beneficiaryCred = cred(0x21);
    byte[] beneficiary = account(filled(28, 0x21));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x03), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x23, 0x03});
    Certificates certs =
        new Certificates(
            1,
            0,
            false,
            0,
            0,
            List.of(new Cert.RegStaking(beneficiaryCred, OptionalLong.of(KEY_DEPOSIT))));
    // in 5 == out 3 + deposit 2: it balances, so conservation cannot refuse it.
    Transaction tx = txWithProposal(txId, spent, INPUT - KEY_DEPOSIT, certs, beneficiary);
    CertState certState =
        CertState.EMPTY.registerStakeKey(Credential.keyHash(filled(28, 0x10)), KEY_DEPOSIT);

    assertDoesNotThrow(
        () -> validator(spent, INPUT, certState, 10).applyTransaction(tx, witnessFor(txId)));
  }

  /** (+) A pre-registered beneficiary is accepted. */
  @Test
  void preRegisteredBeneficiaryIsAccepted() {
    byte[] beneficiary = account(filled(28, 0x21));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x04), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x23, 0x04});
    Transaction tx = txWithProposal(txId, spent, INPUT, Certificates.NONE, beneficiary);
    CertState certState =
        CertState.EMPTY
            .registerStakeKey(Credential.keyHash(filled(28, 0x10)), KEY_DEPOSIT)
            .registerStakeKey(cred(0x21), KEY_DEPOSIT);

    assertDoesNotThrow(
        () -> validator(spent, INPUT, certState, 10).applyTransaction(tx, witnessFor(txId)));
  }

  /**
   * The bootstrap phase (protocol major 9) does not judge beneficiary registration. RV3: it refuses
   * the TreasuryWithdrawals proposal itself first, with {@code DisallowedProposalDuringBootstrap}
   * (cardano-ledger a8202cd7f3 Conway/Rules/Gov.hs:435-443, 483-484), never with the beneficiary
   * failure. This test used to expect acceptance.
   */
  @Test
  void bootstrapPhaseDoesNotJudgeBeneficiaries() {
    byte[] beneficiary = account(filled(28, 0x21));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x05), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x23, 0x05});
    Transaction tx = txWithFullProposal(txId, spent, INPUT, Certificates.NONE, beneficiary);

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator(spent, INPUT, CertState.EMPTY, 9).applyTransaction(tx, witnessFor(txId)));
    assertInstanceOf(
        ConwayApplyTxErr.DisallowedProposalDuringBootstrap.class,
        refused.structuredError().orElseThrow());
  }

  /** (+) The credential projection covers every withdrawal target. */
  @Test
  void credentialsForProjectsBeneficiaryCredentials() {
    byte[] beneficiary = account(filled(28, 0x21));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x06), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x23, 0x06});
    Transaction tx = txWithProposal(txId, spent, INPUT, Certificates.NONE, beneficiary);

    Set<Credential> projected = CertStateSource.credentialsFor(List.of(tx));
    assertTrue(
        projected.contains(Credential.keyHash(filled(28, 0x10))),
        "the return account credential is projected");
    assertTrue(
        projected.contains(cred(0x21)), "the withdrawal beneficiary credential is projected");
  }

  /** (+) The pure helper stays fail-open when no certificate state is wired. */
  @Test
  void nullCertStateDisablesTheBeneficiaryCheck() {
    byte[] beneficiary = account(filled(28, 0x21));
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(0, account(filled(28, 0x10)), withdrawals(beneficiary));
    assertTrue(
        GovStateChecks.unregisteredTreasuryWithdrawalAccounts(List.of(proposal), null).isEmpty(),
        "no cert state ⇒ fail-open (no false reject before the seed lands)");
  }
}
