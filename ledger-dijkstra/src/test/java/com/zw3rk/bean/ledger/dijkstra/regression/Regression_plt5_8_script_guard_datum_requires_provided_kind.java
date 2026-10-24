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

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.guards;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.keyHashCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.nil;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.parentBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.requiredTopLevelGuards;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.scriptCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.uint;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.NativeScript;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * PLT5-8: a script credential in {@code required_top_level_guards} (body key 24) must carry a datum
 * exactly when the hierarchy-wide provided-scripts map knows it as a Plutus script, and no datum
 * when it knows it as native.
 *
 * <p>(-) A native-script guard with a datum is refused, and a Plutus-script guard without one is
 * refused. (+) The same guards with the matching datum state validate. A guard whose script is in
 * neither provided set stays undecided (deferred), as before.
 */
final class Regression_plt5_8_script_guard_datum_requires_provided_kind {

  private static final byte[] DATUM = uint(42);

  /**
   * A {@code script_pubkey = [0, keyhash]} native script satisfied by the suite signer, and its
   * script hash ({@code Blake2b-224(0x00 || scriptCbor)}).
   */
  private static byte[] nativeScriptBytes() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(HierarchyWire.keyHash())
        .toByteArray();
  }

  private static byte[] nativeHash() {
    byte[] script = nativeScriptBytes();
    byte[] tagged = new byte[script.length + 1];
    tagged[0] = 0x00;
    System.arraycopy(script, 0, tagged, 1, script.length);
    return com.zw3rk.bean.crypto.Blake2b.hash224(tagged);
  }

  private static WitnessSet.PlutusScript plutusScript() {
    return new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V1, new byte[] {0x01});
  }

  /** UTxO whose entry carries a native reference script (hash {@link #nativeHash()}). */
  private static Map<Transaction.Input, UtxoEntry> utxoWithNativeRef() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>(HierarchyWire.utxo());
    utxo.put(
        new Transaction.Input(HierarchyWire.PARENT_IN, 0),
        new UtxoEntry(
            HierarchyWire.PARENT_COIN,
            Credential.keyHash(HierarchyWire.keyHash()),
            null,
            MultiAsset.EMPTY,
            null,
            new WitnessSet.NativeScriptWitness(
                nativeHash(),
                new NativeScript.Signature(HierarchyWire.keyHash()),
                nativeScriptBytes()),
            nativeHash(),
            null,
            0));
    return utxo;
  }

  /** UTxO whose entry carries a Plutus reference script. */
  private static Map<Transaction.Input, UtxoEntry> utxoWithPlutusRef() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>(HierarchyWire.utxo());
    WitnessSet.PlutusScript script = plutusScript();
    utxo.put(
        new Transaction.Input(HierarchyWire.PARENT_IN, 0),
        new UtxoEntry(
            HierarchyWire.PARENT_COIN,
            Credential.keyHash(HierarchyWire.keyHash()),
            MultiAsset.EMPTY,
            script));
    return utxo;
  }

  private static void validate(byte[] tx, Map<Transaction.Input, UtxoEntry> utxo) {
    HierarchyWire.validator(utxo).validate(DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42));
  }

  private static byte[] guarded(byte[] guardCred, byte[] datum) {
    return signed(parentBody(guards(guardCred), requiredTopLevelGuards(guardCred, datum)));
  }

  private static void assertMalformedGuardDatums(
      byte[] tx, Map<Transaction.Input, UtxoEntry> utxo) {
    ValidationException refused = assertThrows(ValidationException.class, () -> validate(tx, utxo));
    assertTrue(refused.getMessage().contains("MalformedGuardDatums"), refused.getMessage());
  }

  @Test
  void nativeScriptGuardWithDatumIsRefused() {
    // (-) a native-script guard carrying a datum is malformed.
    assertMalformedGuardDatums(guarded(scriptCredential(nativeHash()), DATUM), utxoWithNativeRef());
  }

  @Test
  void nativeScriptGuardWithoutDatumIsAccepted() {
    // (+) the same native-script guard with a nil datum validates.
    assertDoesNotThrow(
        () -> validate(guarded(scriptCredential(nativeHash()), nil()), utxoWithNativeRef()));
  }

  @Test
  void plutusScriptGuardWithoutDatumIsRefused() {
    // (-) a Plutus-script guard carrying no datum is malformed.
    byte[] hash = plutusScript().scriptHash();
    assertMalformedGuardDatums(guarded(scriptCredential(hash), nil()), utxoWithPlutusRef());
  }

  @Test
  void plutusScriptGuardWithDatumIsAccepted() {
    // (+) the same Plutus-script guard with a datum validates.
    byte[] hash = plutusScript().scriptHash();
    assertDoesNotThrow(() -> validate(guarded(scriptCredential(hash), DATUM), utxoWithPlutusRef()));
  }

  @Test
  void unknownScriptGuardStaysDeferred() {
    // (+) a script hash in neither provided set is undecidable: the datum rule does not fire —
    // the guard still fails, but on the missing-script rule, not on its datum state.
    for (byte[] datum : new byte[][] {DATUM, nil()}) {
      byte[] unknown = filled(28, 0xE7);
      ValidationException refused =
          assertThrows(
              ValidationException.class,
              () -> validate(guarded(scriptCredential(unknown), datum), HierarchyWire.utxo()));
      assertTrue(
          refused.getMessage().contains("MissingScriptWitnessesUTXOW"), refused.getMessage());
      assertTrue(
          !refused.getMessage().contains("MalformedGuardDatums"),
          "an undecidable guard datum must stay deferred: " + refused.getMessage());
    }
  }

  @Test
  void keyHashGuardRuleIsUnchanged() {
    // The pre-existing key-hash rule still holds beside the new script branches.
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validate(
                    signed(
                        parentBody(
                            guards(keyHashCredential()),
                            requiredTopLevelGuards(keyHashCredential(), DATUM))),
                    HierarchyWire.utxo()));
    assertTrue(refused.getMessage().contains("MalformedGuardDatums"), refused.getMessage());
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
