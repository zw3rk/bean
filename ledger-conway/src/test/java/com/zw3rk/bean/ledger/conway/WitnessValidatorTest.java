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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link WitnessValidator}'s missing-script-witness check when reference inputs or
 * reference-script-bearing inputs are present ({@code Z-REFWIT}).
 */
class WitnessValidatorTest {

  private static byte[] bytes(int length, int fill) {
    byte[] out = new byte[length];
    Arrays.fill(out, (byte) fill);
    return out;
  }

  private static Transaction txWithInputsAndRefs(
      List<Transaction.Input> inputs, List<Transaction.Input> referenceInputs) {
    return new Transaction(
        bytes(32, 0x01),
        inputs,
        List.of(),
        0L,
        0L,
        0L,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        referenceInputs,
        -1,
        -1L,
        List.of(),
        List.of());
  }

  private static WitnessSet emptyWitnesses() {
    return new WitnessSet(List.of());
  }

  @Test
  void rejectsMissingScriptWhenReferenceInputCarriesNoScript() {
    byte[] s1 = bytes(28, 0x11);
    Transaction.Input spendIn = new Transaction.Input(bytes(32, 0xA1), 0);
    Transaction.Input refIn = new Transaction.Input(bytes(32, 0xB1), 0);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spendIn, new UtxoEntry(2_000_000L, Credential.scriptHash(s1), MultiAsset.EMPTY));
    utxo.put(
        refIn, new UtxoEntry(2_000_000L, Credential.keyHash(bytes(28, 0x02)), MultiAsset.EMPTY));

    Transaction tx = txWithInputsAndRefs(List.of(spendIn), List.of(refIn));
    WitnessValidator validator = new WitnessValidator(utxo, -1);

    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () -> validator.requireScriptWitnessesPresent(tx, emptyWitnesses(), List.of(spendIn)));
    assertTrue(ex.getMessage().contains("MissingScriptWitnessesUTXOW"), ex.getMessage());
    ConwayApplyTxErr.MissingScripts missing =
        assertInstanceOf(ConwayApplyTxErr.MissingScripts.class, ex.structuredError().orElseThrow());
    assertArrayEquals(s1, missing.scriptHashes().getFirst());
  }

  @Test
  void rejectsMissingScriptWhenReferenceInputCarriesDifferentScript() {
    byte[] s1 = bytes(28, 0x21);
    byte[] s2 = bytes(28, 0x22);
    Transaction.Input spend1 = new Transaction.Input(bytes(32, 0xA2), 0);
    Transaction.Input spend2 = new Transaction.Input(bytes(32, 0xA2), 1);
    Transaction.Input refIn1 = new Transaction.Input(bytes(32, 0xB2), 0);
    Transaction.Input refIn2 = new Transaction.Input(bytes(32, 0xB2), 1);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spend1, new UtxoEntry(2_000_000L, Credential.scriptHash(s1), MultiAsset.EMPTY));
    utxo.put(spend2, new UtxoEntry(2_000_000L, Credential.scriptHash(s2), MultiAsset.EMPTY));
    utxo.put(
        refIn1,
        new UtxoEntry(
            2_000_000L,
            Credential.keyHash(bytes(28, 0x02)),
            null,
            MultiAsset.EMPTY,
            null,
            s1,
            null,
            10));

    Transaction txMissingS2 = txWithInputsAndRefs(List.of(spend1, spend2), List.of(refIn1));
    WitnessValidator validator = new WitnessValidator(utxo, -1);

    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () ->
                validator.requireScriptWitnessesPresent(
                    txMissingS2, emptyWitnesses(), List.of(spend1, spend2)));
    assertTrue(ex.getMessage().contains("MissingScriptWitnessesUTXOW"), ex.getMessage());
    ConwayApplyTxErr.MissingScripts missing =
        assertInstanceOf(ConwayApplyTxErr.MissingScripts.class, ex.structuredError().orElseThrow());
    assertArrayEquals(s2, missing.scriptHashes().getFirst());

    // Valid neighbour: when a second reference input supplies s2, all needed scripts are resolved.
    utxo.put(
        refIn2,
        new UtxoEntry(
            2_000_000L,
            Credential.keyHash(bytes(28, 0x02)),
            null,
            MultiAsset.EMPTY,
            null,
            s2,
            null,
            10));
    Transaction txWithBothRefs =
        txWithInputsAndRefs(List.of(spend1, spend2), List.of(refIn1, refIn2));
    assertDoesNotThrow(
        () ->
            validator.requireScriptWitnessesPresent(
                txWithBothRefs, emptyWitnesses(), List.of(spend1, spend2)));
  }

  @Test
  void defersMissingScriptCheckOnlyWhenReadInputHasUnnamedRefScript() {
    byte[] s1 = bytes(28, 0x31);
    Transaction.Input spendIn = new Transaction.Input(bytes(32, 0xA3), 0);
    Transaction.Input unnamedRefIn = new Transaction.Input(bytes(32, 0xB3), 0);
    Transaction.Input unresolvedRefIn = new Transaction.Input(bytes(32, 0xB4), 0);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spendIn, new UtxoEntry(2_000_000L, Credential.scriptHash(s1), MultiAsset.EMPTY));
    // Unnamed reference script: refScriptSize > 0, referenceScriptHash == null.
    utxo.put(
        unnamedRefIn,
        new UtxoEntry(2_000_000L, Credential.keyHash(bytes(28, 0x02)), MultiAsset.EMPTY, 25));

    WitnessValidator validator = new WitnessValidator(utxo, -1);
    Transaction txUnnamed = txWithInputsAndRefs(List.of(spendIn), List.of(unnamedRefIn));
    assertDoesNotThrow(
        () ->
            validator.requireScriptWitnessesPresent(txUnnamed, emptyWitnesses(), List.of(spendIn)));

    // Unresolved reference input also sets referencesNamed = false.
    Transaction txUnresolved = txWithInputsAndRefs(List.of(spendIn), List.of(unresolvedRefIn));
    assertDoesNotThrow(
        () ->
            validator.requireScriptWitnessesPresent(
                txUnresolved, emptyWitnesses(), List.of(spendIn)));
  }

  @Test
  void hierarchyRejectsMissingScriptWhenSubLevelHasPlainReferenceInput() {
    byte[] s1 = bytes(28, 0x41);
    Transaction.Input topSpend = new Transaction.Input(bytes(32, 0xA4), 0);
    Transaction.Input subSpend = new Transaction.Input(bytes(32, 0xA5), 0);
    Transaction.Input subRef = new Transaction.Input(bytes(32, 0xB5), 0);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        topSpend, new UtxoEntry(2_000_000L, Credential.keyHash(bytes(28, 0x01)), MultiAsset.EMPTY));
    utxo.put(subSpend, new UtxoEntry(2_000_000L, Credential.scriptHash(s1), MultiAsset.EMPTY));
    utxo.put(
        subRef, new UtxoEntry(2_000_000L, Credential.keyHash(bytes(28, 0x02)), MultiAsset.EMPTY));

    Transaction top = txWithInputsAndRefs(List.of(topSpend), List.of());
    Transaction sub = txWithInputsAndRefs(List.of(subSpend), List.of(subRef));

    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () ->
                WitnessValidator.requireHierarchyScriptWitnesses(
                    List.of(top, sub), List.of(emptyWitnesses(), emptyWitnesses()), utxo));
    assertTrue(ex.getMessage().contains("MissingScriptWitnessesUTXOW"), ex.getMessage());

    // Valid neighbour: when subRef carries s1 as its reference script hash, hierarchy passes.
    utxo.put(
        subRef,
        new UtxoEntry(
            2_000_000L,
            Credential.keyHash(bytes(28, 0x02)),
            null,
            MultiAsset.EMPTY,
            null,
            s1,
            null,
            12));
    assertDoesNotThrow(
        () ->
            WitnessValidator.requireHierarchyScriptWitnesses(
                List.of(top, sub), List.of(emptyWitnesses(), emptyWitnesses()), utxo));

    // Unresolved reference input on a hierarchy level sets referencesNamed = false and defers.
    utxo.remove(subRef);
    assertDoesNotThrow(
        () ->
            WitnessValidator.requireHierarchyScriptWitnesses(
                List.of(top, sub), List.of(emptyWitnesses(), emptyWitnesses()), utxo));
  }
}
