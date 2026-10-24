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
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A19: in a Dijkstra hierarchy the missing- and extraneous-script tests are one equality over every
 * level, so a script a level needs may be witnessed on another level.
 *
 * <p>The rule, cardano-ledger {@code d93c6546}: the top transaction's UTXOW unions the needed
 * script hashes of the top transaction and of every sub-transaction, and the witness-script keys of
 * every level, and runs {@code babbageMissingScripts} once over them ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs:252-277}); SUBUTXOW does not run it
 * ({@code Rules/SubUtxow.hs:231-271}). A native script is evaluated per level, against that level's
 * own signers and validity interval, from the scripts the whole hierarchy provides ({@code
 * Utxow.hs:260}, {@code SubUtxow.hs:246}; the provided set is the top transaction's recursive one,
 * {@code Dijkstra.hs:125-133}, {@code :174-201}). The pin {@code a8202cd7f3} is the same. The
 * relays' {@code cardano-ledger-conway-1.22.1.0} runs Babbage's UTXOW on the top transaction and
 * nothing on a sub-transaction; the owner ruled on 2026-10-14 that the Dijkstra era follows {@code
 * d93c6546}.
 *
 * <p>bean ran both tests on each level against that level's own witness set, so a script witnessed
 * on another level was missing on one and extraneous on the other.
 */
final class Regression_a19_hierarchy_script_witnesses_are_judged_together {

  private static final byte[] OTHER_SEED = HierarchyWire.filled(32, 0x24);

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

  // ---- the defect -------------------------------------------------------------------------------

  /** (+) The parent spends a script-locked output whose script the sub-transaction witnesses. */
  @Test
  void aParentsScriptMayBeWitnessedOnTheSubTransaction() {
    byte[] script = keyScript(HierarchyWire.SEED);
    assertAccepted(
        hierarchy(null, seeds(HierarchyWire.SEED), script, seeds(HierarchyWire.SEED)),
        utxo(lockedBy(script), key()));
  }

  /** (+) The sub-transaction spends a script-locked output whose script the parent witnesses. */
  @Test
  void aSubTransactionsScriptMayBeWitnessedOnTheParent() {
    byte[] script = keyScript(HierarchyWire.SEED);
    assertAccepted(
        hierarchy(script, seeds(HierarchyWire.SEED), null, seeds(HierarchyWire.SEED)),
        utxo(key(), lockedBy(script)));
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /** (+) A script witnessed on the level that needs it, as before. */
  @Test
  void aScriptOnItsOwnLevelIsAccepted() {
    byte[] script = keyScript(HierarchyWire.SEED);
    assertAccepted(
        hierarchy(script, seeds(HierarchyWire.SEED), null, seeds(HierarchyWire.SEED)),
        utxo(lockedBy(script), key()));
  }

  /** (−) A script no level needs is extraneous, whichever level carries it. */
  @Test
  void aScriptNoLevelNeedsIsExtraneous() {
    byte[] script = keyScript(HierarchyWire.SEED);
    assertRefused(
        hierarchy(null, seeds(HierarchyWire.SEED), script, seeds(HierarchyWire.SEED)),
        utxo(key(), key()),
        "ExtraneousScriptWitnessesUTXOW");
    assertRefused(
        hierarchy(script, seeds(HierarchyWire.SEED), null, seeds(HierarchyWire.SEED)),
        utxo(key(), key()),
        "ExtraneousScriptWitnessesUTXOW");
  }

  /** (−) A script a level needs and no level witnesses is missing. */
  @Test
  void aScriptNoLevelWitnessesIsMissing() {
    byte[] script = keyScript(HierarchyWire.SEED);
    assertRefused(
        hierarchy(null, seeds(HierarchyWire.SEED), null, seeds(HierarchyWire.SEED)),
        utxo(lockedBy(script), key()),
        "MissingScriptWitnessesUTXOW");
  }

  /**
   * (−) A script witnessed on another level is evaluated against the level that needs it: the
   * parent's script wants a key that signs only the sub-transaction, so the parent's spend fails.
   */
  @Test
  void aScriptIsEvaluatedAgainstTheLevelThatNeedsIt() {
    byte[] script = keyScript(OTHER_SEED);
    assertRefused(
        hierarchy(null, seeds(HierarchyWire.SEED), script, seeds(HierarchyWire.SEED, OTHER_SEED)),
        utxo(lockedBy(script), key()),
        "native script not satisfied");
  }
}
