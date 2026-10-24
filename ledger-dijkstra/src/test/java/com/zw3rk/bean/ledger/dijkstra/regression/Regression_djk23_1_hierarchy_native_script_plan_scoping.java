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

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.FEE;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.body;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.fee;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.inputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.outputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.transaction;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.NativeScript;
import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * DJK23-1: with {@code cardano.bean.script-plan.enforce=true} a valid Dijkstra hierarchy that
 * places a native script witness on one level for an input of another level is still accepted — the
 * per-level script-purpose plan judges missing and extraneous scripts against the whole hierarchy,
 * the way {@code requireHierarchyScriptWitnesses} does.
 *
 * <p>Before the fix the plan ran each level against that level's own witness set only, so a
 * cross-level script was locally extraneous on the level carrying it and locally missing on the
 * level needing it ({@code ExtraneousScripts}/{@code MissingScripts}). The ({@code +}) tests cover
 * both directions (parent provides for the sub-transaction and vice versa) with enforcement on. The
 * ({@code -}) test keeps the guardrail: a script no level needs is still rejected with the
 * hierarchy-wide {@code ExtraneousScriptWitnessesUTXOW}.
 */
final class Regression_djk23_1_hierarchy_native_script_plan_scoping {

  /** {@code [0, key hash]}: satisfied by a signature of {@code seed}'s key. */
  private static byte[] keyScript(byte[] seed) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(Blake2b.hash224(Ed25519.derivePublicKey(seed)))
        .toByteArray();
  }

  private static Credential lockedBy(byte[] script) {
    return Credential.scriptHash(NativeScript.hashOf(script));
  }

  /**
   * A witness set: a vkey witness of each seed over the body, then, when {@code script} is not
   * null, that native script (key 1).
   */
  private static byte[] witnesses(byte[] rawBody, byte[] script, byte[]... seeds) {
    CborWriter w = new CborWriter().writeMapHeader(script == null ? 1 : 2);
    w.writeUInt(0).writeArrayHeader(seeds.length);
    for (byte[] seed : seeds) {
      w.writeArrayHeader(2)
          .writeBytes(Ed25519.derivePublicKey(seed))
          .writeBytes(Ed25519.sign(seed, Blake2b.hash256(rawBody)));
    }
    if (script != null) {
      w.writeUInt(1).writeEncoded(HierarchyWire.set(script));
    }
    return w.toByteArray();
  }

  /**
   * A hierarchy: the parent spends {@link HierarchyWire#PARENT_IN} and carries {@code parentScript}
   * in its witness set, signed by {@code parentSeeds}; the sub-transaction spends {@link
   * HierarchyWire#SUB_IN} and carries {@code subScript}, signed by {@code subSeeds}.
   */
  private static byte[] hierarchy(
      byte[] parentScript, byte[][] parentSeeds, byte[] subScript, byte[][] subSeeds) {
    byte[] subBody = body(inputs(SUB_IN), outputs(SUB_COIN));
    byte[] sub = transaction(subBody, witnesses(subBody, subScript, subSeeds), null);
    byte[] parentBody =
        body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), subTransactions(sub));
    return transaction(parentBody, witnesses(parentBody, parentScript, parentSeeds), null);
  }

  private static byte[][] seeds(byte[]... seeds) {
    return seeds;
  }

  /** The parent's input locked by {@code parentLock}, the sub-transaction's by {@code subLock}. */
  private static Map<Transaction.Input, UtxoEntry> utxo(Credential parentLock, Credential subLock) {
    Map<Transaction.Input, UtxoEntry> utxo = HierarchyWire.utxo();
    utxo.put(
        new Transaction.Input(PARENT_IN, 0),
        new UtxoEntry(PARENT_COIN, parentLock, MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(SUB_IN, 0), new UtxoEntry(SUB_COIN, subLock, MultiAsset.EMPTY));
    return utxo;
  }

  private static Credential key() {
    return Credential.keyHash(HierarchyWire.keyHash());
  }

  private interface ThrowingCheck {
    void run() throws Exception;
  }

  /** Run {@code check} with script-plan enforcement on, restoring the property afterwards. */
  private static void withPlanEnforced(ThrowingCheck check) throws Exception {
    String previous = System.getProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
    System.setProperty(ScriptPurposePlan.ENFORCE_PROPERTY, "true");
    try {
      check.run();
    } finally {
      if (previous == null) {
        System.clearProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
      } else {
        System.setProperty(ScriptPurposePlan.ENFORCE_PROPERTY, previous);
      }
    }
  }

  private static void assertAccepted(byte[] tx, Map<Transaction.Input, UtxoEntry> utxo) {
    assertDoesNotThrow(
        () ->
            HierarchyWire.validator(utxo)
                .validate(DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42)));
  }

  private static void assertRefused(
      byte[] tx, Map<Transaction.Input, UtxoEntry> utxo, String failure) {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                HierarchyWire.validator(utxo)
                    .validate(DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42)));
    assertTrue(refused.getMessage().contains(failure), refused.getMessage());
  }

  // ---- (+) -------------------------------------------------------------------------------

  /** (+) The parent spends a script-locked output whose script the sub-transaction witnesses. */
  @Test
  void parentScriptWitnessedOnSubTransactionIsAcceptedWithPlanEnforced() throws Exception {
    byte[] script = keyScript(HierarchyWire.SEED);
    byte[] tx = hierarchy(null, seeds(HierarchyWire.SEED), script, seeds(HierarchyWire.SEED));
    Map<Transaction.Input, UtxoEntry> utxo = utxo(lockedBy(script), key());
    withPlanEnforced(() -> assertAccepted(tx, utxo));
  }

  /** (+) The sub-transaction spends a script-locked output whose script the parent witnesses. */
  @Test
  void subTransactionScriptWitnessedOnParentIsAcceptedWithPlanEnforced() throws Exception {
    byte[] script = keyScript(HierarchyWire.SEED);
    byte[] tx = hierarchy(script, seeds(HierarchyWire.SEED), null, seeds(HierarchyWire.SEED));
    Map<Transaction.Input, UtxoEntry> utxo = utxo(key(), lockedBy(script));
    withPlanEnforced(() -> assertAccepted(tx, utxo));
  }

  // ---- (-) -------------------------------------------------------------------------------

  /** (−) A script no level needs is still extraneous when the plan is enforced. */
  @Test
  void scriptNoLevelNeedsIsStillExtraneousWithPlanEnforced() throws Exception {
    byte[] script = keyScript(HierarchyWire.SEED);
    withPlanEnforced(
        () ->
            assertRefused(
                hierarchy(null, seeds(HierarchyWire.SEED), script, seeds(HierarchyWire.SEED)),
                utxo(key(), key()),
                "ExtraneousScriptWitnessesUTXOW"));
  }
}
