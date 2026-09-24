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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * RUL-03 ({@code ConwayTxRefScriptsSizeTooBig}) — CONSENSUS-CRITICAL, and previously absent: a
 * transaction pulling in more than 204 800 bytes of reference scripts is rejected by the network,
 * and bean admitted, diffused and packed it. {@code grep -rn "204800\|204_800"} over every {@code
 * src/main} returned nothing; {@code RefScriptsSizeTooBig} existed only in the N2C error codecs, so
 * bean could decode the failure from upstream but never raise it.
 *
 * <p>The machinery was already correct — {@link LedgerValidator}'s {@code
 * totalReferenceScriptsSize} implements {@code txNonDistinctRefScriptsSize} exactly — and fed only
 * the min-fee surcharge. Nothing compared it to a bound. These tests pin the comparison and, more
 * importantly, the two measurement properties a re-implementation would plausibly get wrong.
 *
 * <p>Entry point is {@code requireTransactionCaps} because it is the public seam; the rule is also
 * wired into {@code applyBlockTransaction} (block path) and {@code applyTransaction} (admission),
 * per the in-source discipline that a rule added to one sequence must be added to all three or the
 * Dijkstra per-level path silently drops it.
 */
final class Regression_rul03_ref_script_size_cap {

  private static final int NETWORK = 0;
  private static final long CAP = 204_800L; // LedgerValidator.MAX_REF_SCRIPT_SIZE_PER_TX
  private static final byte[] TXID = filled(32, 0x7E);

  private static final ProtocolParams PP =
      new ProtocolParams(0, 0, 0, 0, 0, 5_000, Ratio.ZERO, 0, 5, 2, 1_000, 1_000);

  @Test
  @DisplayName("the bound is inclusive: exactly 204 800 bytes is accepted")
  void exactlyAtTheCapIsAccepted() {
    // Upstream compares `totalRefScriptSize <= maxRefScriptSizePerTx`, so equality ACCEPTS. This
    // rule decides acceptance at one byte; an off-by-one here is a false reject on a canonical
    // block, which is the direction that wedges a follower.
    Transaction tx = txSpending(input(0xA0));
    LedgerValidator v = validator(Map.of(input(0xA0), entryWithRefScript((int) CAP)));
    assertDoesNotThrow(() -> v.requireTransactionCaps(tx, noWitnesses()));
  }

  @Test
  @DisplayName("one byte over the cap is rejected as RefScriptsSizeTooBig(measured, 204800)")
  void oneByteOverTheCapIsRejected() {
    Transaction tx = txSpending(input(0xA0));
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                validator(Map.of(input(0xA0), entryWithRefScript((int) CAP + 1)))
                    .requireTransactionCaps(tx, noWitnesses()));
    ConwayApplyTxErr err = rejected.structuredError().orElseThrow();
    assertEquals(
        ConwayApplyTxErr.RefScriptsSizeTooBig.class,
        err.getClass(),
        "the structured error must be the one the network raises, so N2C clients see it");
    assertEquals(
        new ConwayApplyTxErr.RefScriptsSizeTooBig(CAP + 1, CAP),
        err,
        "ledger order is (measured, max)");
  }

  @Test
  @DisplayName("FEE-38: sizes are NOT deduped by script hash — the same script twice counts twice")
  void theSameScriptOnTwoEntriesCountsTwice() {
    // The catalogue's named trap. `txNonDistinctRefScriptsSize` dedupes by TxIn, never by script,
    // so one 102_401-byte script sitting on two UTxO entries measures 204_802 and is REJECTED.
    // The natural Java Set<ScriptHash> would measure 102_401, accept, and diffuse a transaction
    // the network rejects — silently, and only for the large-script case nobody fixtures.
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(
            input(0xA0), entryWithRefScript(102_401),
            input(0xA1), entryWithRefScript(102_401));
    Transaction tx = txSpending(input(0xA0), input(0xA1));
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator(utxo).requireTransactionCaps(tx, noWitnesses()));
    assertEquals(
        new ConwayApplyTxErr.RefScriptsSizeTooBig(204_802L, CAP),
        rejected.structuredError().orElseThrow(),
        "two copies of one script must measure 2x, not 1x");
  }

  @Test
  @DisplayName("the union IS deduped by TxIn: an input that both spends and references counts once")
  void anInputInBothSetsCountsOnce() {
    // The other half of the same rule, and the opposite error: the measured set is
    // `referenceInputs ∪ inputs` as a union of TxIn SETS. Counting an input twice because it
    // appears in both lists would measure 409_600 here and false-reject a legal transaction.
    Transaction tx = tx(List.of(input(0xA0)), List.of(input(0xA0)));
    assertDoesNotThrow(
        () ->
            validator(Map.of(input(0xA0), entryWithRefScript((int) CAP)))
                .requireTransactionCaps(tx, noWitnesses()),
        "an input present in both inputs and referenceInputs contributes its script size once");
  }

  @Test
  @DisplayName("an unresolved reference input contributes nothing rather than throwing")
  void anUnresolvedInputContributesNothing() {
    // A missing reference input is a separate validation concern (BadInputsUTxO). This rule must
    // not turn it into a size failure, nor NPE on the absent entry.
    Transaction tx = txSpending(input(0xFF));
    assertDoesNotThrow(
        () -> validator(new HashMap<>()).requireTransactionCaps(tx, noWitnesses()));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static LedgerValidator validator(Map<Transaction.Input, UtxoEntry> utxo) {
    return new LedgerValidator(new HashMap<>(utxo), PP, NETWORK);
  }

  private static UtxoEntry entryWithRefScript(int refScriptSize) {
    return new UtxoEntry(2_000_000L, null, MultiAsset.EMPTY, refScriptSize);
  }

  private static WitnessSet noWitnesses() {
    return new WitnessSet(List.of());
  }

  private static Transaction txSpending(Transaction.Input... inputs) {
    return tx(List.of(inputs), List.of());
  }

  private static Transaction tx(
      List<Transaction.Input> inputs, List<Transaction.Input> referenceInputs) {
    return new Transaction(
        TXID,
        inputs,
        List.of(),
        0L, // fee
        0L, // withdrawals total
        0L, // donation
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(), // requiredSigners
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        referenceInputs,
        -1, // declared network id
        -1L, // currentTreasuryValue
        List.of(), // requiredKeyWitnesses
        List.of(), // withdrawals
        List.of(), // requiredScriptWitnesses
        false);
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
