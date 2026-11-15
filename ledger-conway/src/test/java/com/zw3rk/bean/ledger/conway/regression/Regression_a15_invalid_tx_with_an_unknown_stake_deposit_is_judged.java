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
import com.zw3rk.bean.ledger.conway.MonitoredRule;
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
 * A15: a chain-invalid transaction that deregisters an account whose deposit bean's state cannot
 * name still has its value conservation judged.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: UTXO runs {@code validateValueNotConservedUTxO pp
 * utxo certState txBody} for every transaction, before the {@code is_valid} split ({@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:393}), and the consumed side holds the
 * refund of every deregistration: {@code ppKeyDeposit} for a credential the transaction registered
 * itself, otherwise the deposit the account recorded ({@code shelleyTotalRefundsTxCerts}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:633-660}). Every registered account has
 * one: registration stores {@code ppKeyDeposit} ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Deleg.hs:242, :304}; before Conway {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:307-308}). The relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same ({@code Babbage/Rules/Utxo.hs:400}, {@code
 * Shelley/TxCert.hs:629-656}, {@code Conway/Rules/Deleg.hs:242, :304}, {@code
 * Shelley/Rules/Deleg.hs:272-273}).
 *
 * <p>bean's fold records a deposit only for a registration that carries its coin, so an account
 * registered with certificate tag 0 is registered with no amount. For such an account the priced
 * conservation of a chain-invalid transaction returned without comparing anything, so the
 * transaction's coins did not have to balance. It is now priced at the {@code keyDeposit} of the
 * day, as the chain-valid arm prices it: exact while the parameter has not changed since the
 * registration.
 */
final class Regression_a15_invalid_tx_with_an_unknown_stake_deposit_is_judged {

  private static final long SLOT = 500L * 86_400 + 17;
  private static final long FUNDED = 12_000_000L;
  private static final long KEY_DEPOSIT = 2_000_000L;

  private static final Transaction.Input SPENT = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);
  private static final Credential STAKE = Credential.keyHash(filled(28, 0x33));

  /** Certificate tag 1, the deregistration without a refund coin. */
  private static final Certificates DEREGISTRATION =
      new Certificates(
          0, 1, false, 0, 0, List.of(new Cert.UnRegStaking(STAKE, OptionalLong.empty())));

  /** Registered, and the state cannot say what it deposited: a folded tag-0 registration. */
  private static final CertState UNKNOWN_DEPOSIT =
      CertState.EMPTY.registerStakeKey(STAKE, CertState.DEPOSIT_UNKNOWN);

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) The coins do not balance: refused, as the rule is enforced by default. */
  @Test
  void anUnbalancedChainInvalidDeregistrationIsRefused() {
    for (long out : new long[] {FUNDED + KEY_DEPOSIT + 1, FUNDED + KEY_DEPOSIT - 1, 3 * FUNDED}) {
      LedgerValidator validator = validator(UNKNOWN_DEPOSIT);
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () -> validator.applyBlockTransaction(blockTx(out, DEREGISTRATION), SLOT),
              "output " + out);
      assertInstanceOf(
          ConwayApplyTxErr.ValueNotConserved.class,
          refused.structuredError().orElse(null),
          refused.getMessage());
      assertTrue(validator.contains(COLLATERAL), "a refused block takes no collateral");
    }
  }

  /** (−) Count-only: the same transaction is a counted divergence, and it was judged. */
  @Test
  void anUnbalancedChainInvalidDeregistrationIsCountedWhenNotEnforced() {
    LedgerValidator validator = validator(UNKNOWN_DEPOSIT);
    validator.setBlockEnforce(MonitoredRule.INVALID_TX_RULES, false);
    assertDoesNotThrow(
        () -> validator.applyBlockTransaction(blockTx(3 * FUNDED, DEREGISTRATION), SLOT));
    assertEquals(1, validator.monitoredDivergenceCount(MonitoredRule.INVALID_TX_RULES));
    assertEquals(1, validator.monitoredJudged(MonitoredRule.INVALID_TX_RULES));
  }

  /** (−) A balanced one counts as judged: the comparison ran. */
  @Test
  void aBalancedChainInvalidDeregistrationIsJudged() {
    LedgerValidator validator = validator(UNKNOWN_DEPOSIT);
    assertDoesNotThrow(
        () -> validator.applyBlockTransaction(blockTx(FUNDED + KEY_DEPOSIT, DEREGISTRATION), SLOT));
    assertEquals(1, validator.monitoredJudged(MonitoredRule.INVALID_TX_RULES));
    assertEquals(0, validator.monitoredDivergenceCount(MonitoredRule.INVALID_TX_RULES));
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) Balanced at the parameter, the chain-invalid transaction forfeits its collateral. */
  @Test
  void aBalancedChainInvalidDeregistrationTakesItsCollateral() {
    LedgerValidator validator = validator(UNKNOWN_DEPOSIT);
    assertDoesNotThrow(
        () -> validator.applyBlockTransaction(blockTx(FUNDED + KEY_DEPOSIT, DEREGISTRATION), SLOT));
    assertTrue(validator.contains(SPENT), "a chain-invalid transaction spends its collateral only");
    assertFalse(validator.contains(COLLATERAL));
  }

  /** (+) A recorded deposit is what is refunded, whatever the parameter is today, as before. */
  @Test
  void aRecordedDepositIsStillTheRefund() {
    long recorded = 3_000_000L;
    CertState known = CertState.EMPTY.registerStakeKey(STAKE, recorded);
    assertDoesNotThrow(
        () ->
            validator(known)
                .applyBlockTransaction(blockTx(FUNDED + recorded, DEREGISTRATION), SLOT));
    assertThrows(
        ValidationException.class,
        () ->
            validator(known)
                .applyBlockTransaction(blockTx(FUNDED + KEY_DEPOSIT, DEREGISTRATION), SLOT));
  }

  /** (+) A credential that is not registered refunds nothing, as before. */
  @Test
  void anUnregisteredCredentialRefundsNothing() {
    assertDoesNotThrow(
        () ->
            validator(CertState.EMPTY)
                .applyBlockTransaction(blockTx(FUNDED, DEREGISTRATION), SLOT));
    assertThrows(
        ValidationException.class,
        () ->
            validator(CertState.EMPTY)
                .applyBlockTransaction(blockTx(FUNDED + KEY_DEPOSIT, DEREGISTRATION), SLOT));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static LedgerValidator validator(CertState certState) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    LedgerValidator validator =
        new LedgerValidator(utxo, new ProtocolParams(0, 0, KEY_DEPOSIT, 0), 1);
    validator.setCertState(certState);
    validator.setEpochOfSlot(slot -> slot / 86_400);
    return validator;
  }

  /**
   * A chain-invalid transaction spending {@link #SPENT}, paying {@code out}, with {@code certs}.
   */
  private static ConwayBlockBody.BlockTransaction blockTx(long out, Certificates certs) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x55);
    address[0] = (byte) 0x61; // enterprise, key payment, mainnet
    Transaction tx =
        new Transaction(
            filled(32, 0x5B),
            List.of(SPENT),
            List.of(new Transaction.Output(address, Transaction.Value.ada(out))),
            0,
            0,
            0,
            certs,
            new Transaction.Collateral(List.of(COLLATERAL), null, 0));
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, false);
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
