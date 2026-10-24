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
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.guards;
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
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.NativeScript;
import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * T14: a Dijkstra native script's {@code script_require_guard = (6, credential)} arm is satisfied
 * when the credential is one of the guards (body key 14) of the transaction that needs the script.
 *
 * <p>The rule, the same in all three revisions: {@code DijkstraNativeScriptRaw} decodes tag 6 as
 * {@code DijkstraRequireGuard} (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:292-315}; the Leios testnet's {@code
 * d93c6546} the same; {@code cardano-ledger-conway-1.22.1.0} {@code :250-260}), and {@code
 * evalDijkstraNativeScript} answers {@code RequireGuard cred -> cred `OSet.member` guards} ({@code
 * Scripts.hs:598}; relays {@code :496}) with the guards of the transaction being judged ({@code
 * validateDijkstraNativeScript}, {@code Dijkstra/Tx.hs:343-352}).
 *
 * <p>bean's Conway native-script decoder knew no tag 6, so the witness set did not type and the
 * validator refused the transaction as a deferred novelty, whatever its guards.
 */
final class Regression_t14_require_guard_native_script {

  private static final byte[] OTHER_SEED = HierarchyWire.filled(32, 0x24);

  private static byte[] otherKeyHash() {
    return Blake2b.hash224(Ed25519.derivePublicKey(OTHER_SEED));
  }

  /** {@code [6, [0, key hash]]}: satisfied when that key-hash credential is a guard. */
  private static byte[] requireGuard(byte[] keyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(keyHash)
        .toByteArray();
  }

  private static final byte[] SCRIPT = requireGuard(HierarchyWire.keyHash());

  private static Credential scriptLock() {
    return Credential.scriptHash(NativeScript.hashOf(SCRIPT));
  }

  private static byte[] keyCredential(byte[] keyHash) {
    return new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(keyHash).toByteArray();
  }

  /** Key 0 (one vkey witness per seed) and key 1 ({@link #SCRIPT}). */
  private static byte[] witnesses(byte[] rawBody, byte[]... seeds) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(seeds.length);
    for (byte[] seed : seeds) {
      w.writeArrayHeader(2)
          .writeBytes(Ed25519.derivePublicKey(seed))
          .writeBytes(Ed25519.sign(seed, Blake2b.hash256(rawBody)));
    }
    return w.writeUInt(1).writeEncoded(HierarchyWire.set(SCRIPT)).toByteArray();
  }

  /** A transaction spending the script-locked parent input, with {@code guards} (or none). */
  private static byte[] singleLevel(Field guardsField, byte[]... seeds) {
    byte[] rawBody =
        guardsField == null
            ? body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE))
            : body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), guardsField);
    return transaction(rawBody, witnesses(rawBody, seeds), null);
  }

  /** A hierarchy whose sub-transaction spends the script-locked sub input, under its own guards. */
  private static byte[] subLevel(Field subGuards) {
    byte[] subBody = body(inputs(SUB_IN), outputs(SUB_COIN), subGuards);
    byte[] sub = transaction(subBody, witnesses(subBody, HierarchyWire.SEED), null);
    return HierarchyWire.signed(
        body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), subTransactions(sub)));
  }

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

  private static void validate(byte[] tx, Map<Transaction.Input, UtxoEntry> utxo) {
    HierarchyWire.validator(utxo).validate(DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42));
  }

  // ---- the defect -------------------------------------------------------------------------------

  /** (+) The guard credential is one of the transaction's guards. */
  @Test
  void aRequireGuardWhoseCredentialIsAGuardIsSatisfied() {
    assertDoesNotThrow(
        () ->
            validate(
                singleLevel(guards(keyCredential(HierarchyWire.keyHash())), HierarchyWire.SEED),
                utxo(scriptLock(), key())));
  }

  /** (+) The same on a sub-transaction, under the sub-transaction's own guards. */
  @Test
  void aSubTransactionsRequireGuardReadsItsOwnGuards() {
    assertDoesNotThrow(
        () ->
            validate(
                subLevel(guards(keyCredential(HierarchyWire.keyHash()))),
                utxo(key(), scriptLock())));
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /** (−) The transaction has no guards: the arm is not satisfied. */
  @Test
  void aRequireGuardWithoutGuardsIsNotSatisfied() {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validate(singleLevel(null, HierarchyWire.SEED), utxo(scriptLock(), key())));
    assertTrue(refused.getMessage().contains("native script not satisfied"), refused.getMessage());
  }

  /** (−) The guards name another credential, whose key signs too: the arm is not satisfied. */
  @Test
  void aRequireGuardWhoseCredentialIsNoGuardIsNotSatisfied() {
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validate(
                    singleLevel(
                        guards(keyCredential(otherKeyHash())), HierarchyWire.SEED, OTHER_SEED),
                    utxo(scriptLock(), key())));
    assertTrue(refused.getMessage().contains("native script not satisfied"), refused.getMessage());
  }

  /** (−) Conway has no tag 6: a Conway witness set carrying the arm does not decode. */
  @Test
  void aConwayWitnessSetStillRefusesTheArm() {
    byte[] rawBody = body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE));
    byte[] witnessSet = witnesses(rawBody, HierarchyWire.SEED);
    assertThrows(IllegalStateException.class, () -> ConwayTx.decodeWitnessSet(witnessSet, 9));
    assertThrows(IllegalStateException.class, () -> ConwayTx.decodeWitnessSet(witnessSet, 11));
  }

  /**
   * The same rule when {@link ScriptPurposePlan#ENFORCE_PROPERTY} is set, so the script-purpose
   * plan judges every needed native script again. Upstream has one evaluator for every script
   * purpose, {@code validateDijkstraNativeScript} with the judged level's {@code guardsTxBodyL}
   * (cardano-ledger {@code a8202cd7f3}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
   * Tx.hs:343-352}), so the plan reads the same guards as the witness rule.
   */
  @Nested
  final class UnderTheEnforcedScriptPlan {

    private String previous;

    @BeforeEach
    void enforceThePlan() {
      previous = System.setProperty(ScriptPurposePlan.ENFORCE_PROPERTY, "true");
    }

    @AfterEach
    void restore() {
      if (previous == null) {
        System.clearProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
      } else {
        System.setProperty(ScriptPurposePlan.ENFORCE_PROPERTY, previous);
      }
    }

    /** (+) The guard credential is one of the transaction's guards. */
    @Test
    void aRequireGuardWhoseCredentialIsAGuardIsSatisfied() {
      assertDoesNotThrow(
          () ->
              validate(
                  singleLevel(guards(keyCredential(HierarchyWire.keyHash())), HierarchyWire.SEED),
                  utxo(scriptLock(), key())));
    }

    /** (+) The same on a sub-transaction, under the sub-transaction's own guards. */
    @Test
    void aSubTransactionsRequireGuardReadsItsOwnGuards() {
      assertDoesNotThrow(
          () ->
              validate(
                  subLevel(guards(keyCredential(HierarchyWire.keyHash()))),
                  utxo(key(), scriptLock())));
    }

    /** (−) The guards name another credential, whose key signs too: the arm is not satisfied. */
    @Test
    void aRequireGuardWhoseCredentialIsNoGuardIsNotSatisfied() {
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () ->
                  validate(
                      singleLevel(
                          guards(keyCredential(otherKeyHash())), HierarchyWire.SEED, OTHER_SEED),
                      utxo(scriptLock(), key())));
      assertTrue(
          refused.getMessage().contains("native script not satisfied"), refused.getMessage());
    }
  }
}
