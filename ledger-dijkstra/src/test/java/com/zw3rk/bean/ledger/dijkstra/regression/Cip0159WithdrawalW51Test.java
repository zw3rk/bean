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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.BALANCE;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.decode;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.fundedUtxo;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.plutusV3;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.registeredAccounts;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.scriptRewardAccount;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.scriptRewardCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.validator;
import static com.zw3rk.bean.ledger.dijkstra.regression.W36WithdrawalFixtures.withdrawalTx;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * CIP-0159 (cardano-foundation/CIPs#1367, cardano-ledger #6329) at {@link LeiosPrototype#W51}: a
 * top-level Plutus V1–V3 (legacy-mode) transaction may declare a <b>zero</b> withdrawal from a
 * registered reward account — the withdrawal is then a no-op and any balance the account holds
 * (e.g. a lovelace direct-deposited into it) stays — while a non-zero amount must still drain the
 * account exactly. The same zero withdrawal is refused below W51, where legacy mode keeps
 * {@code EXACT_DRAIN}.
 *
 * <p>Teeth: drop the {@code W51 → ZERO_OR_EXACT_DRAIN} selection in {@code
 * LedgerValidator.withdrawalRule} (or in the hierarchy rule) and the zero-withdrawal acceptance
 * fails with {@code IncompleteWithdrawals}; widen the new rule to any amount up to the balance and
 * the partial-withdrawal refusal fails.
 */
final class Cip0159WithdrawalW51Test {

  private static final WitnessSet.PlutusScript V3 = plutusV3(0x5A);
  private static final Credential SCRIPT_ACCOUNT = scriptRewardCredential(V3.scriptHash());
  private static final long PARTIAL = BALANCE - 40_000L;

  /** (+) W51: a legacy V3 transaction withdrawing 0 from an account holding 1 lovelace passes. */
  @Test
  void w51AcceptsAZeroWithdrawalFromALegacyTransaction() {
    byte[] input = filled(32, 0xB1);
    byte[] tx = legacyTx(input, 0L);
    assertDoesNotThrow(
        () -> legacyValidator(fundedUtxo(input), 1L).validate(decode(tx, LeiosPrototype.W51)),
        "CIP-0159: declared == 0 passes in legacy mode under W51, whatever the balance");
  }

  /** (−) The identical transaction under W49 is still refused: legacy exact drain is unchanged. */
  @Test
  void w49StillRejectsAZeroWithdrawalFromALegacyTransaction() {
    byte[] input = filled(32, 0xB2);
    byte[] tx = legacyTx(input, 0L);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> legacyValidator(fundedUtxo(input), 1L).validate(decode(tx, LeiosPrototype.W49)));
    assertInstanceOf(
        ConwayApplyTxErr.IncompleteWithdrawals.class, refused.structuredError().orElseThrow());
  }

  /** (+) W51: a legacy transaction withdrawing the full balance still drains and passes. */
  @Test
  void w51AcceptsAFullDrainFromALegacyTransaction() {
    byte[] input = filled(32, 0xB3);
    byte[] tx =
        withdrawalTx(input, scriptRewardAccount(V3.scriptHash()), BALANCE, List.of(V3), List.of());
    assertDoesNotThrow(
        () -> legacyValidator(fundedUtxo(input), BALANCE).validate(decode(tx, LeiosPrototype.W51)));
  }

  /** (−) W51: a partial non-zero withdrawal from a legacy transaction is still refused. */
  @Test
  void w51RejectsAPartialWithdrawalFromALegacyTransaction() {
    byte[] input = filled(32, 0xB4);
    byte[] tx =
        withdrawalTx(input, scriptRewardAccount(V3.scriptHash()), PARTIAL, List.of(V3), List.of());
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> legacyValidator(fundedUtxo(input), BALANCE).validate(decode(tx, LeiosPrototype.W51)),
            "only 0 and the full balance pass ZERO_OR_EXACT_DRAIN");
    assertInstanceOf(
        ConwayApplyTxErr.IncompleteWithdrawals.class, refused.structuredError().orElseThrow());
  }

  /** (−) W51: a zero withdrawal from an unregistered account is a missing-account failure. */
  @Test
  void w51RejectsAZeroWithdrawalFromAnUnregisteredAccount() {
    byte[] input = filled(32, 0xB5);
    byte[] tx = legacyTx(input, 0L);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator(fundedUtxo(input), registeredAccounts(Map.of()))
                    .validate(decode(tx, LeiosPrototype.W51)));
    assertInstanceOf(
        ConwayApplyTxErr.WithdrawalsMissingAccounts.class,
        refused.structuredError().orElseThrow(),
        refused.getMessage());
  }

  /**
   * (+) Application: under W51 the pass overlay subtracts the declared amount, so a zero
   * withdrawal leaves the account's balance (here 1 lovelace) exactly as it was, and a full
   * withdrawal drains it to 0.
   */
  @Test
  void thePassOverlayRetainsTheBalanceAfterAZeroWithdrawalUnderW51() {
    byte[] input = filled(32, 0xB6);
    byte[] tx = legacyTx(input, 0L);
    DijkstraLedgerValidator validator = legacyValidator(fundedUtxo(input), 1L);
    RewardAccountView.Overlay pass =
        LedgerValidator.openAccountsPass(
            registeredAccounts(Map.of(SCRIPT_ACCOUNT, 1L)),
            List.of(DijkstraLedgerValidator.conwayProjection(decode(tx, LeiosPrototype.W51))));
    pass.setWithdrawalPrototype(LeiosPrototype.W51);
    validator.pinAccounts(pass);

    assertDoesNotThrow(() -> validator.validate(decode(tx, LeiosPrototype.W51)));
    assertEquals(
        1L, pass.balanceOf(SCRIPT_ACCOUNT), "a 0 withdrawal deducts 0 — the account is not wiped");

    byte[] drainInput = filled(32, 0xB7);
    byte[] drainTx =
        legacyTx(drainInput, BALANCE);
    DijkstraLedgerValidator drainValidator = legacyValidator(fundedUtxo(drainInput), BALANCE);
    RewardAccountView.Overlay drainPass =
        LedgerValidator.openAccountsPass(
            registeredAccounts(Map.of(SCRIPT_ACCOUNT, BALANCE)),
            List.of(DijkstraLedgerValidator.conwayProjection(decode(drainTx, LeiosPrototype.W51))));
    drainPass.setWithdrawalPrototype(LeiosPrototype.W51);
    drainValidator.pinAccounts(drainPass);

    assertDoesNotThrow(() -> drainValidator.validate(decode(drainTx, LeiosPrototype.W51)));
    assertEquals(0L, drainPass.balanceOf(SCRIPT_ACCOUNT), "a full withdrawal drains to 0");
  }

  /** A standalone legacy (V3 witness script, script reward account) withdrawal transaction. */
  private static byte[] legacyTx(byte[] input, long coin) {
    return withdrawalTx(input, scriptRewardAccount(V3.scriptHash()), coin, List.of(V3), List.of());
  }

  private static DijkstraLedgerValidator legacyValidator(
      Map<Transaction.Input, com.zw3rk.bean.ledger.conway.UtxoEntry> utxo, long balance) {
    return validator(utxo, registeredAccounts(Map.of(SCRIPT_ACCOUNT, balance)));
  }
}
