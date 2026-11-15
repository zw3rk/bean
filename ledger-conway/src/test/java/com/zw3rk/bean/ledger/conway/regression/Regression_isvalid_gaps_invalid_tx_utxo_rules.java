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
import org.junit.jupiter.api.Test;

/**
 * <b>ISVALID-GAPS item 3</b>: on the {@code is_valid = false} branch bean checked the collateral
 * rules and the vkey needs, and nothing else of UTXO/UTXOW. Upstream runs both rules before the
 * split, which happens in UTXOS (cardano-ledger {@code a8202cd7f3}): {@code
 * Babbage/Rules/Utxo.hs:393} runs {@code validateValueNotConservedUTxO} unconditionally, and UTXOW
 * judges every script witness the transaction needs.
 *
 * <p>Conservation there prices every deposit from the parameters, not from the certificate's
 * declared coin: CERTS, which checks the declared coin, runs on the Phase2Valid arm only. So a
 * chain-invalid transaction that declares a wrong deposit but balances at the real one is valid
 * upstream, and one that balances only at its declared coin is not.
 *
 * <p>The block path counts and logs these ({@link MonitoredRule#INVALID_TX_RULES}) and rejects only
 * when that rule is enforced.
 */
final class Regression_isvalid_gaps_invalid_tx_utxo_rules {

  private static final long KEY_DEPOSIT = 2_000_000L;
  private static final Credential STAKER = Credential.keyHash(filled(28, 0x11));

  private static final Transaction.Input SPENT = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);
  private static final long FUNDED = 12_000_000L;
  private static final long COLLATERAL_COIN = 5_000_000L;

  // ---- value conservation ----------------------------------------------------------------------

  @Test
  void aChainInvalidTxThatDoesNotBalanceIsCountedAndForfeitsItsCollateral() {
    // Owner approval 2026-10-01 (WS65 pinned defaults): INVALID_TX_RULES now enforces by default;
    // this test's own intent is the count-only path, so it selects that explicitly.
    LedgerValidator v = validator(UtxoEntry.ofCoin(FUNDED));
    v.setBlockEnforce(MonitoredRule.INVALID_TX_RULES, false);
    assertDoesNotThrow(() -> v.applyBlockTransaction(blockTx(FUNDED + 1, Certificates.NONE)));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.INVALID_TX_RULES));
    assertFalse(v.contains(COLLATERAL), "the collateral is consumed, as the chain says");
    assertTrue(v.contains(SPENT), "the regular input is not");
  }

  @Test
  void aChainInvalidTxThatDoesNotBalanceIsRejectedWhenEnforced() {
    LedgerValidator v = validator(UtxoEntry.ofCoin(FUNDED));
    v.setBlockEnforce(MonitoredRule.INVALID_TX_RULES, true);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> v.applyBlockTransaction(blockTx(FUNDED + 1, Certificates.NONE)));
    assertInstanceOf(
        ConwayApplyTxErr.ValueNotConserved.class,
        rejected.structuredError().orElse(null),
        rejected.getMessage());
  }

  @Test
  void aBalancedChainInvalidTxIsNotCounted() {
    LedgerValidator v = validator(UtxoEntry.ofCoin(FUNDED));
    v.setBlockEnforce(MonitoredRule.INVALID_TX_RULES, true);
    assertDoesNotThrow(() -> v.applyBlockTransaction(blockTx(FUNDED, Certificates.NONE)));
  }

  @Test
  void aWrongDeclaredDepositIsPricedAtThePparamsDeposit() {
    // Declares 0 but pays the real 2 ADA deposit: 12 in = 10 out + 2 deposit.
    LedgerValidator v = validator(UtxoEntry.ofCoin(FUNDED));
    v.setBlockEnforce(MonitoredRule.INVALID_TX_RULES, true);
    assertDoesNotThrow(
        () -> v.applyBlockTransaction(blockTx(FUNDED - KEY_DEPOSIT, registration(0))),
        "conservation prices ppKeyDeposit, whatever the certificate declares");
  }

  @Test
  void aTxThatBalancesOnlyAtItsDeclaredDepositIsCounted() {
    // Declares 0 and pays 0: balanced by the declared coin, short by ppKeyDeposit upstream.
    // Owner approval 2026-10-01 (WS65 pinned defaults): INVALID_TX_RULES now enforces by default;
    // this test's own intent is the count-only path, so it selects that explicitly.
    LedgerValidator v = validator(UtxoEntry.ofCoin(FUNDED));
    v.setBlockEnforce(MonitoredRule.INVALID_TX_RULES, false);
    assertDoesNotThrow(() -> v.applyBlockTransaction(blockTx(FUNDED, registration(0))));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.INVALID_TX_RULES));
  }

  // ---- UTXOW -----------------------------------------------------------------------------------

  @Test
  void aChainInvalidTxMissingTheScriptOfItsRegularInputIsCounted() {
    // Owner approval 2026-10-01 (WS65 pinned defaults): INVALID_TX_RULES now enforces by default;
    // this test's own intent is the count-only path, so it selects that explicitly.
    LedgerValidator v =
        validator(new UtxoEntry(FUNDED, Credential.scriptHash(filled(28, 0x44)), MultiAsset.EMPTY));
    v.setBlockEnforce(MonitoredRule.INVALID_TX_RULES, false);
    assertDoesNotThrow(() -> v.applyBlockTransaction(blockTx(FUNDED, Certificates.NONE)));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.INVALID_TX_RULES));
  }

  @Test
  void theSameTxMissingTheScriptIsRejectedWhenEnforced() {
    LedgerValidator v =
        validator(new UtxoEntry(FUNDED, Credential.scriptHash(filled(28, 0x44)), MultiAsset.EMPTY));
    v.setBlockEnforce(MonitoredRule.INVALID_TX_RULES, true);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> v.applyBlockTransaction(blockTx(FUNDED, Certificates.NONE)));
    assertTrue(
        rejected.getMessage().contains("MissingScriptWitnessesUTXOW"), rejected.getMessage());
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static Certificates registration(long declaredDeposit) {
    return new Certificates(
        0, 0, false, 0, 0, List.of(new Cert.RegStaking(STAKER, OptionalLong.of(declaredDeposit))));
  }

  private static LedgerValidator validator(UtxoEntry spent) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, spent);
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(COLLATERAL_COIN));
    LedgerValidator v =
        new LedgerValidator(
            utxo,
            new ProtocolParams(
                0,
                0,
                KEY_DEPOSIT,
                0,
                0,
                0,
                Ratio.ZERO,
                0,
                0,
                0,
                0,
                0,
                0,
                null,
                Ratio.ZERO,
                Ratio.ZERO,
                0,
                0,
                0,
                0,
                18));
    v.setCertState(CertState.EMPTY);
    return v;
  }

  /** A chain-INVALID tx spending {@link #SPENT}, paying {@code out}, with {@code certs}. */
  private static ConwayBlockBody.BlockTransaction blockTx(long out, Certificates certs) {
    Transaction tx =
        new Transaction(
            filled(32, 0x5B),
            List.of(SPENT),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(out))),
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
