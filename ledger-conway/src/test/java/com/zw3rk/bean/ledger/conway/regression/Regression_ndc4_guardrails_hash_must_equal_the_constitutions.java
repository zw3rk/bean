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
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.filled;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.inBlock;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.input;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.noWits;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.parameterChange;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.proposal;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.proposing;
import static com.zw3rk.bean.ledger.conway.regression.NdcGovFixtures.withdrawing;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovStateChecks;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (vectors 00191-00195): a parameter change or a treasury withdrawal must carry exactly the
 * guardrails script hash of the enacted constitution, or the transaction is refused with {@code
 * InvalidGuardrailsScriptHash} (GOV Sum 11).
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Gov.hs:420-426}: {@code
 * checkGuardrailsScriptHash expected actual = failureUnless (actual == expected)}, with {@code
 * StrictMaybe} equality, so none against some, some against none and two different hashes all fail.
 * Run for a treasury withdrawal after {@code TreasuryWithdrawalsNetworkIdMismatch} and before
 * {@code ZeroTreasuryWithdrawals} ({@code :539-549}) and for a parameter change ({@code :557-558});
 * the expected hash is the constitution's ({@code Rules/Ledger.hs:432}). The relays' {@code
 * cardano-ledger-conway-1.22.1.0}: {@code :431-437}, {@code :550-570}.
 *
 * <p>The variant and its codec existed with no raise site and no constitution source. The rule
 * binds at admission, judged only when the enacted constitution is supplied ({@link
 * LedgerValidator.EnactedGovView}); the block path counts it as {@link
 * MonitoredRule#GOV_GUARDRAILS}.
 */
final class Regression_ndc4_guardrails_hash_must_equal_the_constitutions {

  private static final byte[] RETURN_ACCOUNT = account(0x60);
  private static final byte[] SCRIPT = filled(28, 0xA1);
  private static final byte[] OTHER = filled(28, 0xB2);

  private static LedgerValidator.EnactedGovView constitution(Optional<byte[]> guardrails) {
    return new LedgerValidator.EnactedGovView(GovStateChecks.PrevRoots.GENESIS, guardrails);
  }

  private static LedgerValidator admission(Optional<byte[]> guardrails) {
    LedgerValidator v = admissionValidator(input(1));
    // The governance state an admission validator places a proposal's parent in (G1 follow-up:
    // without it the parent rule cannot run, and the proposal is refused).
    v.setGovState(GovState.EMPTY);
    v.setEnactedGovView(constitution(guardrails));
    return v;
  }

  private static Transaction changing(Optional<byte[]> policy) {
    return proposing(
        1, input(1), proposal(RETURN_ACCOUNT, parameterChange(Optional.empty(), policy)));
  }

  private static Transaction withdrawingUnder(Optional<byte[]> policy) {
    return proposing(1, input(1), proposal(RETURN_ACCOUNT, withdrawing(policy, account(0x61))));
  }

  private static ConwayApplyTxErr.InvalidGuardrailsScriptHash refusal(
      LedgerValidator v, Transaction tx) {
    ValidationException refused =
        assertThrows(ValidationException.class, () -> v.applyTransaction(tx, noWits()));
    return assertInstanceOf(
        ConwayApplyTxErr.InvalidGuardrailsScriptHash.class,
        refused.structuredError().orElseThrow());
  }

  // ---- (-) the five fixture shapes ---------------------------------------------------------

  /** (-) 00191: a policy the constitution has no script for. */
  @Test
  void aParameterChangeWithAPolicyUnderAConstitutionWithoutOneIsRefused() {
    ConwayApplyTxErr.InvalidGuardrailsScriptHash err =
        refusal(admission(Optional.empty()), changing(Optional.of(SCRIPT)));
    assertArrayEquals(SCRIPT, err.provided());
    assertNull(err.expected());
  }

  /** (-) 00192: the policy omitted under a constitution that names one. */
  @Test
  void aParameterChangeOmittingTheConstitutionsScriptIsRefused() {
    ConwayApplyTxErr.InvalidGuardrailsScriptHash err =
        refusal(admission(Optional.of(SCRIPT)), changing(Optional.empty()));
    assertNull(err.provided());
    assertArrayEquals(SCRIPT, err.expected());
  }

  /** (-) 00193: another script than the constitution's. */
  @Test
  void aParameterChangeNamingAnotherScriptIsRefused() {
    ConwayApplyTxErr.InvalidGuardrailsScriptHash err =
        refusal(admission(Optional.of(SCRIPT)), changing(Optional.of(OTHER)));
    assertArrayEquals(OTHER, err.provided());
    assertArrayEquals(SCRIPT, err.expected());
  }

  /** (-) 00194: a treasury withdrawal with a policy under a constitution without one. */
  @Test
  void aTreasuryWithdrawalWithAPolicyUnderAConstitutionWithoutOneIsRefused() {
    ConwayApplyTxErr.InvalidGuardrailsScriptHash err =
        refusal(admission(Optional.empty()), withdrawingUnder(Optional.of(SCRIPT)));
    assertArrayEquals(SCRIPT, err.provided());
    assertNull(err.expected());
  }

  /** (-) 00195: a treasury withdrawal omitting the constitution's script. */
  @Test
  void aTreasuryWithdrawalOmittingTheConstitutionsScriptIsRefused() {
    ConwayApplyTxErr.InvalidGuardrailsScriptHash err =
        refusal(admission(Optional.of(SCRIPT)), withdrawingUnder(Optional.empty()));
    assertNull(err.provided());
    assertArrayEquals(SCRIPT, err.expected());
  }

  // ---- (+) ---------------------------------------------------------------------------------

  /** (+) Equal hashes, and neither side naming one. */
  @Test
  void equalGuardrailsAreAccepted() {
    LedgerValidator named = admission(Optional.of(SCRIPT));
    assertDoesNotThrow(
        () -> named.applyTransaction(changing(Optional.of(SCRIPT.clone())), noWits()));
    assertEquals(1, named.monitoredJudged(MonitoredRule.GOV_GUARDRAILS));

    LedgerValidator none = admission(Optional.empty());
    assertDoesNotThrow(() -> none.applyTransaction(changing(Optional.empty()), noWits()));
    assertDoesNotThrow(
        () ->
            admission(Optional.empty())
                .applyTransaction(withdrawingUnder(Optional.empty()), noWits()));
  }

  /** (+) Without the enacted constitution the hash is never guessed: nothing is judged. */
  @Test
  void aValidatorWithoutTheConstitutionDoesNotJudge() {
    LedgerValidator v = admissionValidator(input(1));
    // The roots, so the parent is placed; the constitution's guardrails are not known.
    v.setGovState(GovState.EMPTY);
    v.setEnactedGovView(new LedgerValidator.EnactedGovView(GovStateChecks.PrevRoots.GENESIS, null));
    assertDoesNotThrow(() -> v.applyTransaction(changing(Optional.of(SCRIPT)), noWits()));
    assertEquals(0, v.monitoredJudged(MonitoredRule.GOV_GUARDRAILS));
  }

  /** (+) The other actions carry no policy. */
  @Test
  void anInfoActionCarriesNoPolicy() {
    LedgerValidator v = admission(Optional.of(SCRIPT));
    assertDoesNotThrow(
        () ->
            v.applyTransaction(
                proposing(1, input(1), proposal(RETURN_ACCOUNT, new GovAction.InfoAction())),
                noWits()));
    assertEquals(0, v.monitoredJudged(MonitoredRule.GOV_GUARDRAILS));
  }

  /** (+) A validator not armed for the registration rules (chain data) does not judge. */
  @Test
  void anUnarmedValidatorDoesNotJudgeAtAdmission() {
    LedgerValidator v = blockValidator(input(1));
    v.setEnactedGovView(constitution(Optional.of(SCRIPT)));
    assertDoesNotThrow(() -> v.applyTransaction(changing(Optional.empty()), noWits()));
  }

  // ---- the order within a treasury withdrawal ----------------------------------------------

  /** The wrong network is reported before the guardrails, the guardrails before the zero sum. */
  @Test
  void aTreasuryWithdrawalIsTestedForNetworkThenGuardrailsThenZeroSum() {
    GovAction.TreasuryWithdrawals zeroSum =
        new GovAction.TreasuryWithdrawals(
            java.util.List.of(account(0x61)), java.util.List.of(0L), 0L, Optional.of(OTHER));
    Transaction tx = proposing(1, input(1), proposal(RETURN_ACCOUNT, zeroSum));

    // Guardrails (wrong) and the zero sum both fail: upstream reports the guardrails first.
    LedgerValidator v = admission(Optional.of(SCRIPT));
    refusal(v, tx);

    // Zero sum alone fails when the guardrails agree.
    LedgerValidator agrees = admission(Optional.of(OTHER));
    ValidationException zero =
        assertThrows(ValidationException.class, () -> agrees.applyTransaction(tx, noWits()));
    assertInstanceOf(
        ConwayApplyTxErr.ZeroTreasuryWithdrawals.class, zero.structuredError().orElseThrow());

    // The wrong network precedes both: a withdrawal to a mainnet account on a testnet validator.
    byte[] mainnet = account(0x62);
    mainnet[0] = (byte) 0xE1;
    LedgerValidator net =
        new LedgerValidator(NdcGovFixtures.utxo(input(1)), new ProtocolParams(0, 0), 0);
    net.enforceRegistrationRules();
    net.setEnactedGovView(constitution(Optional.of(SCRIPT)));
    Transaction wrongNetwork =
        proposing(
            1,
            input(1),
            proposal(
                RETURN_ACCOUNT,
                new GovAction.TreasuryWithdrawals(
                    java.util.List.of(mainnet), java.util.List.of(0L), 0L, Optional.of(OTHER))));
    ValidationException mismatch =
        assertThrows(ValidationException.class, () -> net.applyTransaction(wrongNetwork, noWits()));
    assertInstanceOf(
        ConwayApplyTxErr.TreasuryWithdrawalNetworkMismatch.class,
        mismatch.structuredError().orElseThrow());
  }

  // ---- the block path ----------------------------------------------------------------------

  /** The block path counts the mismatch and refuses it only when the rule is enforced. */
  @Test
  void theBlockPathCountsAMismatchAndEnforcesItOnlyWhenTheRuleIsOn() {
    LedgerValidator counting = blockValidator(input(1));
    counting.setEnactedGovView(constitution(Optional.of(SCRIPT)));
    counting.beginBlock();
    assertDoesNotThrow(
        () -> counting.applyBlockTransaction(inBlock(changing(Optional.empty())), 10));
    assertEquals(1, counting.monitoredDivergenceCount(MonitoredRule.GOV_GUARDRAILS));
    assertEquals(1, counting.monitoredJudged(MonitoredRule.GOV_GUARDRAILS));

    LedgerValidator enforcing = blockValidator(input(1));
    enforcing.setEnactedGovView(constitution(Optional.of(SCRIPT)));
    enforcing.setBlockEnforce(MonitoredRule.GOV_GUARDRAILS, true);
    enforcing.beginBlock();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> enforcing.applyBlockTransaction(inBlock(changing(Optional.empty())), 10));
    assertInstanceOf(
        ConwayApplyTxErr.InvalidGuardrailsScriptHash.class,
        refused.structuredError().orElseThrow());
  }
}
