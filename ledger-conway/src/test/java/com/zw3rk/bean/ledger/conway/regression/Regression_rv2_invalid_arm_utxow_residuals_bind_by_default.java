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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.NativeScript;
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
import org.junit.jupiter.api.Test;

/**
 * RV2: a chain-invalid ({@code is_valid = false}) transaction in a followed block still owes UTXOW
 * and UTXO, and the block path refuses it by default.
 *
 * <p>cardano-ledger {@code a8202cd7f3}: LEDGER runs UTXOW outside the is_valid split ({@code
 * Conway/Rules/Ledger.hs:444-455}); UTXOW judges every needed native script ({@code
 * Babbage/Rules/Utxow.hs:364}), the exact provided-script set ({@code :369}) and the vkey need set
 * ({@code :381-384}); UTXO checks value conservation unconditionally ({@code
 * Babbage/Rules/Utxo.hs:393}). Bean runs these through {@link MonitoredRule#INVALID_TX_RULES},
 * enforced by default since WS65 (2026-10-01, {@code MonitoredRule.DEFAULT_ENFORCED}); {@code
 * -Dcardano.bean.invalidTxRules.blockEnforce=false} is the kill-switch back to count-only. These
 * cases run with no property and no {@code setBlockEnforce} call, so they pin the default, and each
 * refusal is paired with the kill-switch arm that applies the same block, so the case would fail if
 * the default were count-only.
 */
final class Regression_rv2_invalid_arm_utxow_residuals_bind_by_default {

  private static final Transaction.Input SPENT = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);
  private static final long FUNDED = 12_000_000L;
  private static final long COLLATERAL_COIN = 5_000_000L;

  /** The native script that locks {@link #SPENT}: its hash, given with the witness. */
  private static final byte[] SCRIPT_HASH = filled(28, 0x44);

  /** A key no witness holds: the script fails. */
  private static final NativeScript UNSIGNED = new NativeScript.Signature(filled(28, 0x66));

  /** {@code ScriptAll []}: the script passes. */
  private static final NativeScript ALWAYS = new NativeScript.All(List.of());

  // ---- (-) a failing native script on a REGULAR input --------------------------------------

  @Test
  void aFailingNativeScriptOnARegularInputIsRefusedByDefault() {
    LedgerValidator v = validator(scriptLocked());
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> v.applyBlockTransaction(invalidTx(FUNDED, scriptWitness(UNSIGNED))));
    ConwayApplyTxErr.FailingNativeScripts err =
        assertInstanceOf(
            ConwayApplyTxErr.FailingNativeScripts.class, refused.structuredError().orElseThrow());
    assertArrayEquals(SCRIPT_HASH, err.scriptHashes().get(0));
    assertEquals(
        java.util.Optional.of(MonitoredRule.INVALID_TX_RULES.name()),
        v.lastEnforcedBlockRejectionCause());
    assertTrue(v.contains(COLLATERAL), "a refused transaction consumes nothing");
  }

  /** The kill-switch arm of the same block: applied and counted, so the default is what binds. */
  @Test
  void theKillSwitchAppliesTheSameBlockAndCountsIt() {
    LedgerValidator v = validator(scriptLocked());
    v.setBlockEnforce(MonitoredRule.INVALID_TX_RULES, false);
    assertDoesNotThrow(() -> v.applyBlockTransaction(invalidTx(FUNDED, scriptWitness(UNSIGNED))));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.INVALID_TX_RULES));
    assertFalse(v.contains(COLLATERAL), "the chain-invalid tx forfeits its collateral");
  }

  // ---- (+) the positive control -------------------------------------------------------------

  @Test
  void aPassingNativeScriptOnARegularInputIsAppliedByDefault() {
    LedgerValidator v = validator(scriptLocked());
    assertDoesNotThrow(() -> v.applyBlockTransaction(invalidTx(FUNDED, scriptWitness(ALWAYS))));
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.INVALID_TX_RULES));
    assertFalse(v.contains(COLLATERAL), "the chain-invalid tx forfeits its collateral");
    assertTrue(v.contains(SPENT), "and leaves its regular input unspent");
  }

  // ---- (-) the other residuals ---------------------------------------------------------------

  /** TX-10, the provided-script set: a script no input, policy or credential needs. */
  @Test
  void anExtraneousScriptWitnessIsRefusedByDefault() {
    LedgerValidator v = validator(UtxoEntry.ofCoin(FUNDED));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> v.applyBlockTransaction(invalidTx(FUNDED, scriptWitness(ALWAYS))));
    assertInstanceOf(
        ConwayApplyTxErr.ExtraneousScripts.class, refused.structuredError().orElseThrow());
  }

  /** TX-10, missing: the input's script is not provided. */
  @Test
  void aMissingScriptWitnessIsRefusedByDefault() {
    LedgerValidator v = validator(scriptLocked());
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> v.applyBlockTransaction(invalidTx(FUNDED, new WitnessSet(List.of()))));
    assertInstanceOf(
        ConwayApplyTxErr.MissingScripts.class, refused.structuredError().orElseThrow());
  }

  /** Priced value conservation (UTXO :393): consumed 12 ada, produced 11. */
  @Test
  void anUnbalancedChainInvalidTxIsRefusedByDefault() {
    LedgerValidator v = validator(UtxoEntry.ofCoin(FUNDED));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                v.applyBlockTransaction(invalidTx(FUNDED - 1_000_000L, new WitnessSet(List.of()))));
    assertInstanceOf(
        ConwayApplyTxErr.ValueNotConserved.class, refused.structuredError().orElseThrow());
  }

  // ---- fixtures ------------------------------------------------------------------------------

  private static UtxoEntry scriptLocked() {
    return new UtxoEntry(FUNDED, Credential.scriptHash(SCRIPT_HASH), MultiAsset.EMPTY);
  }

  private static WitnessSet scriptWitness(NativeScript script) {
    return new WitnessSet(
        List.of(), List.of(new WitnessSet.NativeScriptWitness(SCRIPT_HASH, script)));
  }

  /**
   * The parameters {@code Regression_isvalid_gaps_invalid_tx_utxo_rules} uses: deposits present
   * (key deposit 2 ada), so conservation is priced and judged.
   */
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
                2_000_000L,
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

  /** A chain-INVALID tx spending {@link #SPENT}, paying {@code out}, witnessed by {@code ws}. */
  private static ConwayBlockBody.BlockTransaction invalidTx(long out, WitnessSet ws) {
    Transaction tx =
        new Transaction(
            filled(32, 0x5C),
            List.of(SPENT),
            List.of(
                new Transaction.Output(
                    com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00),
                    Transaction.Value.ada(out))),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(COLLATERAL), null, 0));
    return new ConwayBlockBody.BlockTransaction(tx, filled(20, 0), ws, filled(10, 0), null, false);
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
