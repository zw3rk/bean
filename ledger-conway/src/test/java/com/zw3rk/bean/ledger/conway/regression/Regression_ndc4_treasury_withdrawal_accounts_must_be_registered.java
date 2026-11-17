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

import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.account;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.admissionValidator;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.blockValidator;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.inBlock;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.input;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.noWits;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.proposal;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.scriptAccount;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.withdrawing;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (vectors 00117-00119): every account a treasury-withdrawal proposal pays must be registered
 * in the certificate state CERTS left, or the transaction is refused with {@code
 * TreasuryWithdrawalReturnAccountsDoNotExist} (GOV Sum 17), naming the missing accounts.
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:504-519}: inside {@code unless
 * (hardforkConwayBootstrapPhase pv)}, right after {@code ProposalReturnAccountDoesNotExist}, {@code
 * isAccountRegistered (withdrawalAddress ^. accountAddressCredentialL) (certDState ^. accountsL)}
 * for each withdrawal and {@code failOnNonEmpty (Map.keys nonRegisteredAccounts)}. The relays'
 * {@code cardano-ledger-conway-1.22.1.0} has the same rule at {@code :515-530}. GOV reads {@code
 * certStateAfterCERTS} ({@code Rules/Ledger.hs:428-434}).
 *
 * <p>Bean had no rule and no variant: such a proposal was admitted, and its treasury withdrawal
 * went nowhere at enactment. The rule binds at admission and is counted on the block path as {@link
 * MonitoredRule#GOV_TREASURY_ACCOUNTS}.
 */
final class Regression_ndc4_treasury_withdrawal_accounts_must_be_registered {

  /** The proposal's own return account: registered at every tip of this class. */
  private static final byte[] RETURN_ACCOUNT = account(0x60);

  private static final byte[] PAID_A = account(0x61);
  private static final byte[] PAID_B = account(0x62);

  private static Credential credentialOf(byte[] account) {
    byte[] hash = new byte[28];
    System.arraycopy(account, 1, hash, 0, 28);
    return new Credential((account[0] & 0x10) != 0, hash);
  }

  /** The tip's certificate state: the return account and the given payees are registered. */
  private static CertState registered(byte[]... accounts) {
    CertState state = CertState.EMPTY.registerStakeKey(credentialOf(RETURN_ACCOUNT), 0);
    for (byte[] account : accounts) {
      state = state.registerStakeKey(credentialOf(account), 0);
    }
    return state;
  }

  private static LedgerValidator admission(CertState tip) {
    LedgerValidator v = admissionValidator(input(1));
    v.setCertState(tip);
    v.requireCertState();
    return v;
  }

  private static Transaction paying(byte[]... accounts) {
    return NdcGovFixtures.proposing(
        1, input(1), proposal(RETURN_ACCOUNT, withdrawing(Optional.empty(), accounts)));
  }

  private static ConwayApplyTxErr.TreasuryWithdrawalReturnAccountsDoNotExist missing(
      ValidationException refused) {
    return assertInstanceOf(
        ConwayApplyTxErr.TreasuryWithdrawalReturnAccountsDoNotExist.class,
        refused.structuredError().orElseThrow());
  }

  // ---- (-) ---------------------------------------------------------------------------------

  /** (-) 00117: the one payee is not registered. */
  @Test
  void aMissingPayeeIsRefused() {
    LedgerValidator v = admission(registered());

    ValidationException refused =
        assertThrows(ValidationException.class, () -> v.applyTransaction(paying(PAID_A), noWits()));

    ConwayApplyTxErr.TreasuryWithdrawalReturnAccountsDoNotExist err = missing(refused);
    assertEquals(1, err.rewardAccounts().size());
    assertArrayEquals(PAID_A, err.rewardAccounts().get(0));
  }

  /** (-) 00119: of two payees only the unregistered one is named. */
  @Test
  void onlyTheMissingPayeeOfTwoIsNamed() {
    LedgerValidator v = admission(registered(PAID_A));

    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> v.applyTransaction(paying(PAID_A, PAID_B), noWits()));

    ConwayApplyTxErr.TreasuryWithdrawalReturnAccountsDoNotExist err = missing(refused);
    assertEquals(1, err.rewardAccounts().size());
    assertArrayEquals(PAID_B, err.rewardAccounts().get(0));
  }

  /** (-) 00118: several are missing, all are named, in upstream's map-key order. */
  @Test
  void everyMissingPayeeIsNamedInTheOrderOfUpstreamsMapKeys() {
    LedgerValidator v = admission(registered());
    byte[] script = scriptAccount(0x63);

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> v.applyTransaction(paying(PAID_B, PAID_A, script), noWits()));

    List<byte[]> named = missing(refused).rewardAccounts();
    assertEquals(3, named.size());
    assertArrayEquals(script, named.get(0), "a script credential sorts before a key hash");
    assertArrayEquals(PAID_A, named.get(1));
    assertArrayEquals(PAID_B, named.get(2));
  }

  /** (-) A key account is not the script account of the same hash. */
  @Test
  void aKeyAccountDoesNotRegisterTheScriptAccountOfTheSameHash() {
    LedgerValidator v = admission(registered(PAID_A));
    byte[] scriptTwin = scriptAccount(0x61);

    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> v.applyTransaction(paying(scriptTwin), noWits()));

    assertArrayEquals(scriptTwin, missing(refused).rewardAccounts().get(0));
  }

  // ---- (+) ---------------------------------------------------------------------------------

  /** (+) Every payee is registered. */
  @Test
  void registeredPayeesAreAccepted() {
    LedgerValidator v = admission(registered(PAID_A, PAID_B));
    assertDoesNotThrow(() -> v.applyTransaction(paying(PAID_A, PAID_B), noWits()));
    assertEquals(1, v.monitoredJudged(MonitoredRule.GOV_TREASURY_ACCOUNTS));
  }

  /** (+) GOV reads the state CERTS left: a payee the same transaction registers counts. */
  @Test
  void aPayeeTheSameTransactionRegistersIsAccepted() {
    LedgerValidator v = admission(registered());
    v.setRewardAccounts(NdcGovFixtures.noRegisteredAccounts());
    Transaction tx =
        NdcGovFixtures.tx(
            1,
            input(1),
            new Certificates(
                1,
                0,
                false,
                0,
                0,
                List.of(new Cert.RegStaking(credentialOf(PAID_A), OptionalLong.of(0)))),
            new Governance.TxGovernance(
                List.of(proposal(RETURN_ACCOUNT, withdrawing(Optional.empty(), PAID_A))),
                Map.of()));

    assertDoesNotThrow(() -> v.applyTransaction(tx, noWits()));
  }

  /**
   * In the Conway bootstrap phase (major 9) upstream does not test the payees (Gov.hs:504-519 run
   * `unless` the bootstrap phase). RV3: it refuses the proposal itself first, with {@code
   * DisallowedProposalDuringBootstrap} ({@code checkBootstrapProposal}, Gov.hs:435-443, 483-484): a
   * TreasuryWithdrawals is no bootstrap action. This test used to expect acceptance.
   */
  @Test
  void theBootstrapPhaseDoesNotTestThePayees() {
    LedgerValidator v = admission(registered());
    v.setProtocolMajor(9);
    // Anchored, so the refusal's envelope carries the procedure (review N3-1).
    Transaction tx =
        NdcGovFixtures.proposing(
            1,
            input(1),
            NdcGovFixtures.proposalWithAnchor(
                RETURN_ACCOUNT, withdrawing(Optional.empty(), PAID_A)));
    ValidationException refused =
        assertThrows(ValidationException.class, () -> v.applyTransaction(tx, noWits()));
    assertInstanceOf(
        ConwayApplyTxErr.DisallowedProposalDuringBootstrap.class,
        refused.structuredError().orElseThrow());
    assertEquals(0, v.monitoredJudged(MonitoredRule.GOV_TREASURY_ACCOUNTS));
  }

  /**
   * (+) GOV23-1 judges at admission even when the validator is not armed for the registration
   * rules: an unregistered beneficiary is refused immediately post-bootstrap (on the block path the
   * same verdict is counted via {@link MonitoredRule#GOV_TREASURY_ACCOUNTS} instead).
   */
  @Test
  void anUnarmedValidatorJudgesAtAdmission() {
    LedgerValidator v = blockValidator(input(1));
    v.setCertState(registered());
    ValidationException refused =
        assertThrows(ValidationException.class, () -> v.applyTransaction(paying(PAID_A), noWits()));
    assertTrue(
        refused.getMessage().contains("TreasuryWithdrawalReturnAccountsDoNotExist"),
        "the rejection names the failure, was: " + refused.getMessage());
  }

  // ---- the block path ----------------------------------------------------------------------

  /** The block path counts the proposal and refuses it only when the rule is enforced. */
  @Test
  void theBlockPathCountsTheMissingPayeeAndEnforcesItOnlyWhenTheRuleIsOn() {
    LedgerValidator counting = blockValidator(input(1));
    counting.setCertState(registered());
    counting.beginBlock();
    assertDoesNotThrow(() -> counting.applyBlockTransaction(inBlock(paying(PAID_A)), 10));
    assertEquals(1, counting.monitoredDivergenceCount(MonitoredRule.GOV_TREASURY_ACCOUNTS));
    assertEquals(1, counting.monitoredJudged(MonitoredRule.GOV_TREASURY_ACCOUNTS));

    LedgerValidator enforcing = blockValidator(input(1));
    enforcing.setCertState(registered());
    enforcing.setBlockEnforce(MonitoredRule.GOV_TREASURY_ACCOUNTS, true);
    enforcing.beginBlock();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> enforcing.applyBlockTransaction(inBlock(paying(PAID_A)), 10));
    assertArrayEquals(PAID_A, missing(refused).rewardAccounts().get(0));
  }

  /** The block path with every payee registered counts a judgement and no divergence. */
  @Test
  void theBlockPathCountsARegisteredPayeeAsJudged() {
    LedgerValidator v = blockValidator(input(1));
    v.setCertState(registered(PAID_A));
    v.beginBlock();
    v.applyBlockTransaction(inBlock(paying(PAID_A)), 10);
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.GOV_TREASURY_ACCOUNTS));
    assertEquals(1, v.monitoredJudged(MonitoredRule.GOV_TREASURY_ACCOUNTS));
  }
}
