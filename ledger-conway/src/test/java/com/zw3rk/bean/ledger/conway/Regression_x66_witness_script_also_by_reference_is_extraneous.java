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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * X66 (TX-10): a witness script whose hash a resolved input also provides as a reference script is
 * extraneous.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:215-223} ({@code
 * babbageMissingScripts}):
 *
 * <pre>{@code
 * neededNonRefs = sNeeded `Set.difference` sRefs
 * missing = neededNonRefs `Set.difference` sReceived
 * extra = sReceived `Set.difference` neededNonRefs
 * }</pre>
 *
 * with {@code sRefs = keysSet (getReferenceScripts utxo (referenceInputs ∪ inputs))} ({@code
 * :367-369}; {@code Babbage/UTxO.hs:150-166}), reached by Conway's UTXOW ({@code
 * Conway/Rules/Utxow.hs:209}), failing with {@code ExtraneousScriptWitnessesUTXOW} (Conway UTXOW
 * tag 9, {@code :247}). A Dijkstra hierarchy judges the same function over every level together
 * ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs:262-277}). The relays'
 * cardano-ledger-conway-1.22.1.0 has the same rule ({@code Babbage/Rules/Utxow.hs:219-227,
 * :351-353}; {@code Babbage/UTxO.hs:141-157}; Conway UTXOW tag 9 at {@code
 * Conway/Rules/Utxow.hs:259}).
 *
 * <p>Hand-built: a key-locked spent input, the script {@code S} needed through a script credential
 * ({@code requiredScriptWitnesses}), and a native script {@code S} that always validates, so the
 * only rule the transaction can break is the one under test.
 */
final class Regression_x66_witness_script_also_by_reference_is_extraneous {

  private static final byte[] S = filled(28, 0x5A);
  private static final byte[] T = filled(28, 0x7B);
  private static final NativeScript ALWAYS = new NativeScript.All(List.of());

  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0x01), 0);
  private static final Transaction.Input REF = new Transaction.Input(filled(32, 0x02), 0);
  private static final Transaction.Input SUB_SPENT = new Transaction.Input(filled(32, 0x03), 0);
  private static final byte[] TX_ID = filled(32, 0x0C);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(coin));
  }

  /** One spent input, the given reference inputs, and {@code needs} as script-credential needs. */
  private static Transaction tx(
      byte[] txId,
      Transaction.Input spent,
      List<Transaction.Input> referenceInputs,
      List<byte[]> needs) {
    return new Transaction(
        txId,
        List.of(spent),
        List.of(output(1_000_000)),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        referenceInputs,
        -1,
        -1,
        List.of(),
        List.of(),
        needs,
        false);
  }

  /** An output carrying the native reference script {@code hash}. */
  private static UtxoEntry withNativeReference(long coin, byte[] hash) {
    return new UtxoEntry(
        coin,
        null,
        null,
        MultiAsset.EMPTY,
        null,
        new WitnessSet.NativeScriptWitness(hash, ALWAYS),
        hash,
        null,
        4);
  }

  private static WitnessSet witnessing(byte[] hash) {
    return new WitnessSet(List.of(), List.of(new WitnessSet.NativeScriptWitness(hash, ALWAYS)));
  }

  private static ConwayBlockBody.BlockTransaction inBlock(Transaction tx, WitnessSet ws) {
    return new ConwayBlockBody.BlockTransaction(tx, filled(50, 0), ws, filled(20, 0), null, true);
  }

  /** The UTxO: the spent input, and the reference input carrying the reference script {@code r}. */
  private static Map<Transaction.Input, UtxoEntry> utxo(byte[] r) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(1_000_000));
    utxo.put(REF, withNativeReference(2_000_000, r));
    return utxo;
  }

  private static void assertExtraneous(byte[] hash, ValidationException e) {
    assertTrue(e.getMessage().contains("ExtraneousScriptWitnessesUTXOW"), e.getMessage());
    ConwayApplyTxErr.ExtraneousScripts err =
        assertInstanceOf(
            ConwayApplyTxErr.ExtraneousScripts.class,
            e.structuredError().orElseThrow(),
            e.getMessage());
    assertEquals(1, err.scriptHashes().size(), e.getMessage());
    assertArrayEquals(hash, err.scriptHashes().get(0), e.getMessage());
  }

  // ---- (-) refused: the witness script is also a reference script ----

  @Test
  void aWitnessScriptAlsoOnAReferenceInputIsRefusedInABlock() {
    Transaction tx = tx(TX_ID, SPENT, List.of(REF), List.of(S));
    LedgerValidator validator = new LedgerValidator(utxo(S));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator.applyBlockTransaction(inBlock(tx, witnessing(S))));
    assertExtraneous(S, e);
    assertTrue(validator.contains(SPENT), "the refused transaction spent nothing");
  }

  @Test
  void aWitnessScriptAlsoOnAReferenceInputIsRefusedAtAdmission() {
    Transaction tx = tx(TX_ID, SPENT, List.of(REF), List.of(S));
    LedgerValidator validator = new LedgerValidator(utxo(S));
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> validator.applyTransaction(tx, witnessing(S)));
    assertExtraneous(S, e);
  }

  /** {@code sRefs} reads the spent inputs too ({@code referenceInputs ∪ inputs}). */
  @Test
  void aWitnessScriptAlsoOnASpentInputIsRefused() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, withNativeReference(1_000_000, S));
    Transaction tx = tx(TX_ID, SPENT, List.of(), List.of(S));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> new LedgerValidator(utxo).applyBlockTransaction(inBlock(tx, witnessing(S))));
    assertExtraneous(S, e);
  }

  /** Key 8 (rc-2026w41): a PlutusV4 witness script is a witness script like any other. */
  @Test
  void aPlutusV4WitnessScriptAlsoOnAReferenceInputIsRefused() {
    WitnessSet.PlutusScript v4 =
        new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V4, new byte[] {0x41, 0x01});
    byte[] hash = v4.scriptHash();
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(1_000_000));
    utxo.put(REF, new UtxoEntry(2_000_000, null, MultiAsset.EMPTY, v4));
    Transaction tx = tx(TX_ID, SPENT, List.of(REF), List.of(hash));
    LedgerValidator validator = new LedgerValidator(utxo);
    validator.setPlutusV4WitnessScripts(List.of(v4));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator.applyBlockTransaction(inBlock(tx, new WitnessSet(List.of()))));
    assertExtraneous(hash, e);
  }

  /**
   * A hierarchy: the parent needs and witnesses {@code S}, a sub-transaction's reference input
   * carries {@code S} ({@code Dijkstra/Rules/Utxow.hs:264-277}: {@code refScripts} over the inputs
   * and reference inputs of every level).
   */
  @Test
  void aHierarchyWitnessScriptAlsoOnASubLevelReferenceInputIsRefused() {
    Map<Transaction.Input, UtxoEntry> utxo = utxo(S);
    utxo.put(SUB_SPENT, UtxoEntry.ofCoin(1_000_000));
    Transaction parent = tx(TX_ID, SPENT, List.of(), List.of(S));
    Transaction sub = tx(filled(32, 0x0D), SUB_SPENT, List.of(REF), List.of());
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                LedgerValidator.requireHierarchyScriptWitnesses(
                    List.of(parent, sub), List.of(witnessing(S), new WitnessSet(List.of())), utxo));
    assertExtraneous(S, e);
  }

  // ---- (+) the valid neighbours ----

  @Test
  void theWitnessScriptAloneIsAccepted() {
    Map<Transaction.Input, UtxoEntry> utxo = utxo(S);
    Transaction tx = tx(TX_ID, SPENT, List.of(), List.of(S));
    LedgerValidator validator = new LedgerValidator(utxo);
    validator.applyBlockTransaction(inBlock(tx, witnessing(S)));
    assertFalse(validator.contains(SPENT), "the transaction applied");
  }

  @Test
  void theReferenceScriptAloneIsAccepted() {
    Transaction tx = tx(TX_ID, SPENT, List.of(REF), List.of(S));
    LedgerValidator validator = new LedgerValidator(utxo(S));
    validator.applyBlockTransaction(inBlock(tx, new WitnessSet(List.of())));
    assertFalse(validator.contains(SPENT), "the transaction applied");
  }

  @Test
  void aWitnessScriptBesideADifferentReferenceScriptIsAccepted() {
    Transaction tx = tx(TX_ID, SPENT, List.of(REF), List.of(S));
    LedgerValidator validator = new LedgerValidator(utxo(T));
    validator.applyBlockTransaction(inBlock(tx, witnessing(S)));
    assertFalse(validator.contains(SPENT), "the transaction applied");
    LedgerValidator admission = new LedgerValidator(utxo(T));
    assertDoesNotThrow(() -> admission.applyTransaction(tx, witnessing(S)));
  }

  @Test
  void aHierarchyWitnessScriptBesideADifferentReferenceScriptIsAccepted() {
    Map<Transaction.Input, UtxoEntry> utxo = utxo(T);
    utxo.put(SUB_SPENT, UtxoEntry.ofCoin(1_000_000));
    Transaction parent = tx(TX_ID, SPENT, List.of(), List.of(S));
    Transaction sub = tx(filled(32, 0x0D), SUB_SPENT, List.of(REF), List.of());
    assertDoesNotThrow(
        () ->
            LedgerValidator.requireHierarchyScriptWitnesses(
                List.of(parent, sub), List.of(witnessing(S), new WitnessSet(List.of())), utxo));
  }
}
