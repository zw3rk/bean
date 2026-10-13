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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.NativeScript;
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
 * C3: a native script a transaction needs is evaluated when it is supplied by reference, as it is
 * when it is supplied in the witness set.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:226-244} ({@code
 * validateFailedBabbageScripts}, run at {@code :364}): every native script among the scripts
 * <em>provided</em> whose hash is <em>needed</em> must validate, else {@code
 * ScriptWitnessNotValidatingUTXOW}. The provided scripts are the witness set's and the reference
 * scripts on the resolved spending and reference inputs ({@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/UTxO.hs}, {@code getBabbageScriptsProvided}). UTXOW
 * sits above the {@code is_valid} split, so the rule binds on a followed block transaction whatever
 * its flag. The relays' {@code cardano-ledger-conway-1.22.1.0} has the same rule at {@code
 * Babbage/Rules/Utxow.hs:230-248}, run at {@code :348}.
 *
 * <p>bean looked a needed hash up among the witness-set native scripts only. A script-locked output
 * whose native script was supplied by reference was therefore spent without the script being run.
 */
final class Regression_c3_native_reference_script_is_evaluated {

  private static final long SLOT = 200;

  /** {@code [4, 100]}: invalid before slot 100, so a transaction must start at 100 or later. */
  private static final byte[] LOCK_RAW =
      new CborWriter().writeArrayHeader(2).writeUInt(4).writeUInt(100).toByteArray();

  private static final WitnessSet.NativeScriptWitness LOCK =
      new WitnessSet.NativeScriptWitness(
          NativeScript.hashOf(LOCK_RAW), NativeScript.decode(LOCK_RAW), LOCK_RAW);

  private static final Transaction.Input LOCKED = input(0x01);
  private static final Transaction.Input REFERENCE = input(0x02);
  private static final Transaction.Input PLAIN = input(0x03);

  private static final Transaction.ValidityInterval FROM_100 =
      new Transaction.ValidityInterval(OptionalLong.of(100), OptionalLong.empty());

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) A followed, phase-2-valid transaction: the reference script is not satisfied. */
  @Test
  void aFollowedSpendWhoseNativeReferenceScriptFailsIsRefused() {
    LedgerValidator validator = validator(scriptLocked(), carrying(LOCK));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator.applyBlockTransaction(
                    blockTx(spending(LOCKED, REFERENCE, Transaction.ValidityInterval.ALWAYS)),
                    SLOT));
    assertFailingScript(refused);
    assertTrue(validator.contains(LOCKED), "a refused transaction spends nothing");
  }

  /** (−) The same transaction at admission, on a validator that does not build the plan. */
  @Test
  void admissionRefusesASpendWhoseNativeReferenceScriptFails() {
    LedgerValidator validator = validator(scriptLocked(), carrying(LOCK));
    validator.setScriptPlanEnforce(false);
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator.applyTransaction(
                    spending(LOCKED, REFERENCE, Transaction.ValidityInterval.ALWAYS),
                    new WitnessSet(List.of())));
    assertFailingScript(refused);
    assertTrue(validator.contains(LOCKED));
  }

  /**
   * (−) The reference script may sit on a <em>spent</em> input: upstream reads reference scripts
   * from the spending and the reference inputs alike.
   */
  @Test
  void aReferenceScriptOnASpentInputIsEvaluatedToo() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(LOCKED, scriptLocked());
    utxo.put(PLAIN, carrying(LOCK));
    LedgerValidator validator = new LedgerValidator(utxo);
    Transaction tx =
        transaction(
            List.of(LOCKED, PLAIN), List.of(), Transaction.ValidityInterval.ALWAYS, 20, 0x5B);
    ValidationException refused =
        assertThrows(ValidationException.class, () -> validator.applyBlockTransaction(blockTx(tx)));
    assertFailingScript(refused);
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) The same script, satisfied by the validity interval: the spend applies on both paths. */
  @Test
  void aSatisfiedNativeReferenceScriptStillSpends() {
    LedgerValidator followed = validator(scriptLocked(), carrying(LOCK));
    assertDoesNotThrow(
        () -> followed.applyBlockTransaction(blockTx(spending(LOCKED, REFERENCE, FROM_100)), SLOT));
    assertFalse(followed.contains(LOCKED), "the script-locked output is spent");
    assertTrue(followed.contains(REFERENCE), "a reference input is read, never spent");

    LedgerValidator admitting = validator(scriptLocked(), carrying(LOCK));
    assertDoesNotThrow(
        () ->
            admitting.applyTransaction(
                spending(LOCKED, REFERENCE, FROM_100), new WitnessSet(List.of())));
    assertFalse(admitting.contains(LOCKED));
  }

  /**
   * (+) A reference script nobody needs is not run: upstream filters the provided native scripts by
   * the needed hashes before it evaluates one.
   */
  @Test
  void anUnneededFailingReferenceScriptDoesNotRefuseTheTransaction() {
    LedgerValidator validator = validator(UtxoEntry.ofCoin(10), carrying(LOCK));
    assertDoesNotThrow(
        () ->
            validator.applyBlockTransaction(
                blockTx(spending(LOCKED, REFERENCE, Transaction.ValidityInterval.ALWAYS)), SLOT));
    assertFalse(validator.contains(LOCKED));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static void assertFailingScript(ValidationException refused) {
    ConwayApplyTxErr.FailingNativeScripts failure =
        assertInstanceOf(
            ConwayApplyTxErr.FailingNativeScripts.class,
            refused.structuredError().orElse(null),
            refused.getMessage());
    assertEquals(1, failure.scriptHashes().size());
    assertArrayEquals(LOCK.scriptHash(), failure.scriptHashes().get(0));
  }

  /** An output locked by {@link #LOCK}'s hash, holding 10 lovelace. */
  private static UtxoEntry scriptLocked() {
    return new UtxoEntry(10, Credential.scriptHash(LOCK.scriptHash()), MultiAsset.EMPTY);
  }

  /** An output with no payment credential that carries {@code script} as its reference script. */
  private static UtxoEntry carrying(WitnessSet.NativeScriptWitness script) {
    return new UtxoEntry(
        10,
        null,
        null,
        MultiAsset.EMPTY,
        null,
        script,
        script.scriptHash(),
        null,
        script.rawScript().length);
  }

  private static LedgerValidator validator(UtxoEntry locked, UtxoEntry reference) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(LOCKED, locked);
    utxo.put(REFERENCE, reference);
    return new LedgerValidator(utxo);
  }

  /** Spends {@code spent} (10 lovelace, all of it the fee) and reads {@code reference}. */
  private static Transaction spending(
      Transaction.Input spent, Transaction.Input reference, Transaction.ValidityInterval validity) {
    return transaction(List.of(spent), List.of(reference), validity, 10, 0x5A);
  }

  private static Transaction transaction(
      List<Transaction.Input> inputs,
      List<Transaction.Input> references,
      Transaction.ValidityInterval validity,
      long fee,
      int id) {
    return new Transaction(
        filled(32, id),
        inputs,
        List.of(),
        fee,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        validity,
        MultiAsset.EMPTY,
        references,
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        false,
        Governance.TxGovernance.EMPTY);
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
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
