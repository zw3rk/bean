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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * HC41: UTXOW's failure precedence and payloads follow upstream's {@code babbageUtxowTransition}
 * (cardano-ledger {@code a8202cd7f3} {@code Babbage/Rules/Utxow.hs:356-387}): failing native
 * scripts first ({@code validateFailedBabbageScripts}, the whole failing set), extraneous before
 * missing script witnesses ({@code babbageMissingScripts}, {@code :215-219}), and only then the
 * vkey signatures ({@code validateVerifiedWits}).
 *
 * <p>(-) Before the fix a doubly-invalid transaction reported InvalidWitnesses (or
 * MissingScriptWitnesses) where a stock node reports ScriptWitnessNotValidating (or
 * ExtraneousScriptWitnesses), and a failing-script payload carried one hash. (+) A transaction
 * whose only fault is a bad signature still reports InvalidWitnesses.
 */
final class Regression_hc41_utxow_failure_precedence {

  private static byte[] bytes(int length, int fill) {
    byte[] out = new byte[length];
    Arrays.fill(out, (byte) fill);
    return out;
  }

  private static final byte[] S_LOW = bytes(28, 0x21);
  private static final byte[] S_HIGH = bytes(28, 0x7e);
  private static final Transaction.Input IN_HIGH = new Transaction.Input(bytes(32, 0xA1), 0);
  private static final Transaction.Input IN_LOW = new Transaction.Input(bytes(32, 0xA2), 0);

  private static Transaction spending(List<Transaction.Input> inputs) {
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
        List.of(),
        -1,
        -1L,
        List.of(),
        List.of());
  }

  /** {@code script_any []}: never satisfied. */
  private static WitnessSet.NativeScriptWitness failing(byte[] hash) {
    return new WitnessSet.NativeScriptWitness(hash, new NativeScript.Any(List.of()));
  }

  private static WitnessSet.VkeyWitness forgedVkey() {
    return new WitnessSet.VkeyWitness(bytes(32, 0x09), bytes(64, 0x00));
  }

  private static Map<Transaction.Input, UtxoEntry> scriptLocked() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(IN_HIGH, new UtxoEntry(2_000_000L, Credential.scriptHash(S_HIGH), MultiAsset.EMPTY));
    utxo.put(IN_LOW, new UtxoEntry(2_000_000L, Credential.scriptHash(S_LOW), MultiAsset.EMPTY));
    return utxo;
  }

  @Test
  void failingScriptsPrecedeABadSignatureAndCarryTheWholeSet() {
    Transaction tx = spending(List.of(IN_HIGH, IN_LOW));
    WitnessSet ws = new WitnessSet(List.of(forgedVkey()), List.of(failing(S_HIGH), failing(S_LOW)));
    WitnessValidator validator = new WitnessValidator(scriptLocked(), -1);
    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> validator.requireWitnesses(tx, ws, tx.inputs()));
    ConwayApplyTxErr.FailingNativeScripts failing =
        assertInstanceOf(
            ConwayApplyTxErr.FailingNativeScripts.class, refused.structuredError().orElseThrow());
    assertEquals(2, failing.scriptHashes().size());
    assertArrayEquals(S_LOW, failing.scriptHashes().get(0)); // the Set's order
    assertArrayEquals(S_HIGH, failing.scriptHashes().get(1));
  }

  @Test
  void extraneousScriptsPrecedeMissingOnes() {
    // IN_LOW needs S_LOW, which is not supplied (missing); S_HIGH is supplied but needed by none
    // (extraneous). Upstream reports ExtraneousScriptWitnessesUTXOW first.
    Transaction tx = spending(List.of(IN_LOW));
    WitnessSet ws = new WitnessSet(List.of(), List.of(failing(S_HIGH)));
    WitnessValidator validator = new WitnessValidator(scriptLocked(), -1);
    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> validator.requireScriptWitnesses(tx, ws, tx.inputs()));
    ConwayApplyTxErr.ExtraneousScripts extra =
        assertInstanceOf(
            ConwayApplyTxErr.ExtraneousScripts.class, refused.structuredError().orElseThrow());
    assertArrayEquals(S_HIGH, extra.scriptHashes().getFirst());
  }

  @Test
  void missingScriptsCarryTheWholeSet() {
    Transaction tx = spending(List.of(IN_HIGH, IN_LOW));
    WitnessValidator validator = new WitnessValidator(scriptLocked(), -1);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.requireScriptWitnesses(tx, new WitnessSet(List.of()), tx.inputs()));
    ConwayApplyTxErr.MissingScripts missing =
        assertInstanceOf(
            ConwayApplyTxErr.MissingScripts.class, refused.structuredError().orElseThrow());
    assertEquals(2, missing.scriptHashes().size());
    assertArrayEquals(S_LOW, missing.scriptHashes().get(0));
    assertArrayEquals(S_HIGH, missing.scriptHashes().get(1));
  }

  @Test
  void aBadSignatureAloneIsStillInvalidWitnesses() {
    // (+) control: no script needed, one forged vkey witness.
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        IN_LOW, new UtxoEntry(2_000_000L, Credential.keyHash(bytes(28, 0x33)), MultiAsset.EMPTY));
    Transaction tx = spending(List.of(IN_LOW));
    WitnessSet ws = new WitnessSet(List.of(forgedVkey()));
    WitnessValidator validator = new WitnessValidator(utxo, -1);
    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> validator.requireWitnesses(tx, ws, tx.inputs()));
    assertInstanceOf(
        ConwayApplyTxErr.InvalidWitnesses.class, refused.structuredError().orElseThrow());
  }

  // ---- L5: the order across the UTXOW call sites and the plan's payloads ----------------------

  @Test
  void anExtraneousScriptPrecedesABadSignatureAtTheSeam() {
    // L5 (-): requireInputsAndWitnesses ran the signatures before TX-10, so a tx with a forged
    // vkey AND an unneeded witness script reported InvalidWitnesses; upstream reports
    // ExtraneousScriptWitnessesUTXOW first (babbageMissingScripts before validateVerifiedWits).
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        IN_LOW, new UtxoEntry(2_000_000L, Credential.keyHash(bytes(28, 0x33)), MultiAsset.EMPTY));
    Transaction tx = spending(List.of(IN_LOW));
    WitnessSet.NativeScriptWitness unneeded =
        new WitnessSet.NativeScriptWitness(S_HIGH, new NativeScript.All(List.of()));
    WitnessSet ws = new WitnessSet(List.of(forgedVkey()), List.of(unneeded));
    LedgerValidator validator = new LedgerValidator(utxo);
    ValidationException refused =
        assertThrows(ValidationException.class, () -> validator.requireInputsAndWitnesses(tx, ws));
    assertInstanceOf(
        ConwayApplyTxErr.ExtraneousScripts.class, refused.structuredError().orElseThrow());
  }

  @Test
  void thePlanReportsWholeSetsInUpstreamOrder() {
    // L5 (-): the plan threw the first missing script / failing native script it met, one hash.
    Transaction tx = spending(List.of(IN_HIGH, IN_LOW));
    ValidationException missing =
        assertThrows(
            ValidationException.class,
            () -> ScriptPurposePlan.enforce(tx, new WitnessSet(List.of()), scriptLocked(), true));
    ConwayApplyTxErr.MissingScripts m =
        assertInstanceOf(
            ConwayApplyTxErr.MissingScripts.class, missing.structuredError().orElseThrow());
    assertEquals(2, m.scriptHashes().size());
    ValidationException failing =
        assertThrows(
            ValidationException.class,
            () ->
                ScriptPurposePlan.enforce(
                    tx,
                    new WitnessSet(List.of(), List.of(failing(S_HIGH), failing(S_LOW))),
                    scriptLocked(),
                    true));
    ConwayApplyTxErr.FailingNativeScripts f =
        assertInstanceOf(
            ConwayApplyTxErr.FailingNativeScripts.class, failing.structuredError().orElseThrow());
    assertEquals(2, f.scriptHashes().size());
    assertArrayEquals(S_LOW, f.scriptHashes().get(0));
  }

  @Test
  void thePlanReportsAFailingScriptBeforeAMissingOne() {
    // L5 (-): need order put IN_HIGH's missing script ahead of IN_LOW's failing one; upstream's
    // validateFailedBabbageScripts runs before babbageMissingScripts.
    Transaction tx = spending(List.of(IN_HIGH, IN_LOW));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                ScriptPurposePlan.enforce(
                    tx, new WitnessSet(List.of(), List.of(failing(S_LOW))), scriptLocked(), true));
    assertInstanceOf(
        ConwayApplyTxErr.FailingNativeScripts.class, refused.structuredError().orElseThrow());
  }
}
