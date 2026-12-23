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
 * CIP-0159 (cardano-foundation/CIPs#1367, cardano-ledger issue #6329, fixed by PR #6362 {@code
 * df89a0763}) is <b>not</b> part of {@link LeiosPrototype#W51}: #6362 merged 2026-12-17, 14 commits
 * after the rc-2026w51 ledger pin {@code 8261c3ff4} (cardano-node {@code 644be620} {@code
 * cabal.project:194-197}), whose {@code Dijkstra/Rules/Entities.hs:399-409} still fails {@code
 * WithdrawalAmountsInexactInLegacyMode} on any non-draining amount, zero included. So under W51 a
 * top-level Plutus V1–V3 (legacy-mode) transaction must still drain the account exactly: a zero
 * withdrawal from an account holding a balance is refused, exactly as under W49. A bean that
 * accepted it would admit and forge a transaction every W51 node refuses.
 *
 * <p>Teeth: re-arm {@code ZERO_OR_EXACT_DRAIN} for W51 in {@code LedgerValidator.withdrawalRule}
 * (or in the hierarchy rule) and the W51 zero-withdrawal refusal fails; widen legacy mode to any
 * amount up to the balance and the partial-withdrawal refusal fails.
 *
 * <p><b>W51A (cardano-node 11.3.0).</b> The drop-in replacement's pin contains #6362, so the same
 * transaction under {@link LeiosPrototype#W51A} takes {@code ZERO_OR_EXACT_DRAIN}: a zero
 * withdrawal from a registered account passes whatever its balance (positive or zero) and leaves
 * the balance unchanged, a partial non-zero withdrawal is still {@code IncompleteWithdrawals}, and
 * an unregistered account is still {@code WithdrawalsMissingAccounts}. The W51 tests above stay as
 * the pin regression: W51 remains the rc-2026w51 rules.
 */
final class Cip0159WithdrawalW51Test {

  private static final WitnessSet.PlutusScript V3 = plutusV3(0x5A);
  private static final Credential SCRIPT_ACCOUNT = scriptRewardCredential(V3.scriptHash());
  private static final long PARTIAL = BALANCE - 40_000L;

  /**
   * (−) W51: a legacy V3 transaction withdrawing 0 from an account holding 1 lovelace is refused —
   * the W51 pin has no CIP-0159 (#6362), so legacy mode is still the exact drain.
   */
  @Test
  void w51StillRejectsAZeroWithdrawalFromALegacyTransaction() {
    byte[] input = filled(32, 0xB1);
    byte[] tx = legacyTx(input, 0L);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> legacyValidator(fundedUtxo(input), 1L).validate(decode(tx, LeiosPrototype.W51)),
            "no CIP-0159 at the rc-2026w51 pin: declared 0 against balance 1 is inexact");
    assertInstanceOf(
        ConwayApplyTxErr.IncompleteWithdrawals.class, refused.structuredError().orElseThrow());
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
            () ->
                legacyValidator(fundedUtxo(input), BALANCE)
                    .validate(decode(tx, LeiosPrototype.W51)),
            "only the full balance passes EXACT_DRAIN");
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
   * (+) Application: under W51 the pass overlay refuses the zero withdrawal against a funded
   * account (no CIP-0159), and a full withdrawal drains it to 0.
   */
  @Test
  void thePassOverlayDrainsAFullWithdrawalUnderW51() {
    byte[] input = filled(32, 0xB6);
    byte[] tx = legacyTx(input, 0L);
    DijkstraLedgerValidator validator = legacyValidator(fundedUtxo(input), 1L);
    RewardAccountView.Overlay pass =
        LedgerValidator.openAccountsPass(
            registeredAccounts(Map.of(SCRIPT_ACCOUNT, 1L)),
            List.of(DijkstraLedgerValidator.conwayProjection(decode(tx, LeiosPrototype.W51))));
    pass.setWithdrawalPrototype(LeiosPrototype.W51);
    validator.pinAccounts(pass);

    assertThrows(
        ValidationException.class, () -> validator.validate(decode(tx, LeiosPrototype.W51)));

    byte[] drainInput = filled(32, 0xB7);
    byte[] drainTx = legacyTx(drainInput, BALANCE);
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

  /**
   * (+) W51A: the identical zero withdrawal now passes — CIP-0159 (#6362) is in the 11.3.0 pin, and
   * a zero top-level withdrawal is allowed whatever the account balance.
   */
  @Test
  void w51aAcceptsAZeroWithdrawalFromALegacyTransaction() {
    byte[] input = filled(32, 0xC1);
    byte[] tx = legacyTx(input, 0L);
    assertDoesNotThrow(
        () -> legacyValidator(fundedUtxo(input), BALANCE).validate(decode(tx, LeiosPrototype.W51A)),
        "ZERO_OR_EXACT_DRAIN: declared 0 against a positive balance is a no-op");
  }

  /** (+) W51A: a zero withdrawal from a zero-balance registered account passes too. */
  @Test
  void w51aAcceptsAZeroWithdrawalFromAZeroBalanceAccount() {
    byte[] input = filled(32, 0xC2);
    byte[] tx = legacyTx(input, 0L);
    assertDoesNotThrow(
        () -> legacyValidator(fundedUtxo(input), 0L).validate(decode(tx, LeiosPrototype.W51A)));
  }

  /**
   * (−) W51A: a partial non-zero withdrawal is still refused — only zero or the exact drain pass.
   */
  @Test
  void w51aRejectsAPartialWithdrawalFromALegacyTransaction() {
    byte[] input = filled(32, 0xC3);
    byte[] tx =
        withdrawalTx(input, scriptRewardAccount(V3.scriptHash()), PARTIAL, List.of(V3), List.of());
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                legacyValidator(fundedUtxo(input), BALANCE)
                    .validate(decode(tx, LeiosPrototype.W51A)));
    assertInstanceOf(
        ConwayApplyTxErr.IncompleteWithdrawals.class, refused.structuredError().orElseThrow());
  }

  /**
   * (−) W51A: an overdrawn withdrawal fails as EXACT_DRAIN's mismatch does, never as up-to-balance.
   */
  @Test
  void w51aRejectsAnOverdrawingWithdrawalFromALegacyTransaction() {
    byte[] input = filled(32, 0xC4);
    byte[] tx =
        withdrawalTx(
            input, scriptRewardAccount(V3.scriptHash()), BALANCE + 1, List.of(V3), List.of());
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                legacyValidator(fundedUtxo(input), BALANCE)
                    .validate(decode(tx, LeiosPrototype.W51A)));
    assertInstanceOf(
        ConwayApplyTxErr.IncompleteWithdrawals.class, refused.structuredError().orElseThrow());
  }

  /**
   * (−) W51A: a zero withdrawal from an unregistered account is still a missing-account failure.
   */
  @Test
  void w51aRejectsAZeroWithdrawalFromAnUnregisteredAccount() {
    byte[] input = filled(32, 0xC5);
    byte[] tx = legacyTx(input, 0L);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator(fundedUtxo(input), registeredAccounts(Map.of()))
                    .validate(decode(tx, LeiosPrototype.W51A)));
    assertInstanceOf(
        ConwayApplyTxErr.WithdrawalsMissingAccounts.class,
        refused.structuredError().orElseThrow(),
        refused.getMessage());
  }

  /**
   * (+) Application: under W51A the pass overlay admits the zero withdrawal and the account keeps
   * its balance (a zero withdrawal is a no-op, unlike the W51 refusal above).
   */
  @Test
  void thePassOverlayKeepsTheBalanceAfterAZeroWithdrawalUnderW51a() {
    byte[] input = filled(32, 0xC6);
    byte[] tx = legacyTx(input, 0L);
    DijkstraLedgerValidator validator = legacyValidator(fundedUtxo(input), BALANCE);
    RewardAccountView.Overlay pass =
        LedgerValidator.openAccountsPass(
            registeredAccounts(Map.of(SCRIPT_ACCOUNT, BALANCE)),
            List.of(DijkstraLedgerValidator.conwayProjection(decode(tx, LeiosPrototype.W51A))));
    pass.setWithdrawalPrototype(LeiosPrototype.W51A);
    validator.pinAccounts(pass);

    assertDoesNotThrow(() -> validator.validate(decode(tx, LeiosPrototype.W51A)));
    assertEquals(BALANCE, pass.balanceOf(SCRIPT_ACCOUNT), "a zero withdrawal leaves the balance");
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
