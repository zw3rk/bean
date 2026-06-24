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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.NativeScript;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Phase-1 validation of a <em>Conway-shaped</em> Dijkstra transaction (Increment 1b). The Dijkstra
 * body keys 0-22 are byte-identical to Conway, so the {@link DijkstraLedgerValidator} reuses
 * ledger-conway's UTXO (inputs-exist), UTXOW (vkey / native-script witnessing) and value
 * conservation checks against a read-only {@link DijkstraLedgerValidator.UtxoView}. These tests pin
 * the four core outcomes:
 *
 * <ul>
 *   <li>(+) a valid Conway-shaped Dijkstra tx (input present in the view, correct vkey witness,
 *       value conserved) PASSES;
 *   <li>(-) a tx spending a missing input FAILS (UTXO BadInputsUTxO);
 *   <li>(-) a tx with a missing / incorrect vkey witness FAILS (UTXOW);
 *   <li>(-) a tx whose value is not conserved FAILS.
 * </ul>
 *
 * <p>The Dijkstra-only features (guards key 14, sub_transactions key 23, direct_deposits key 25,
 * account_balance_intervals key 26) are <b>deferred</b> this increment by <em>assert-absent</em>: a
 * tx carrying any of them is rejected as out-of-scope rather than silently mis-validated (their
 * extra conservation / witnessing terms are not yet accounted). The final test pins that contract.
 */
final class DijkstraLedgerValidatorTest {

  private static final byte[] SEED = filled(32, 0x42);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  // ---- wire builders --------------------------------------------------------

  /** A Conway-shaped tx_body {0: set[input], 1: [output], 2: fee} (keys 0-22 are unchanged). */
  private static byte[] conwayShapedBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0) // inputs
        .writeTag(258) // set
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1) // outputs
        .writeArrayHeader(1)
        .writeMapHeader(2) // post-alonzo output {0: addr, 1: value}
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2) // fee
        .writeUInt(fee)
        .toByteArray();
  }

  /** Wrap a body + raw witness set + nil aux into the 3-element Dijkstra transaction. */
  private static byte[] standaloneTx(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  /** A witness set carrying one vkey witness {0: [[vkey, signature]]} that signs {@code bodyId}. */
  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  /** An empty witness set {}. */
  private static byte[] emptyWitnessSet() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  /** A read-only view over a fixed {@code txin -> UtxoEntry} map. */
  private static DijkstraLedgerValidator.UtxoView viewOf(Map<Transaction.Input, UtxoEntry> utxo) {
    return input -> Optional.ofNullable(utxo.get(input));
  }

  private static Map<Transaction.Input, UtxoEntry> utxoWith(
      Transaction.Input input, UtxoEntry entry) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, entry);
    return utxo;
  }

  // ---- (+) valid Conway-shaped Dijkstra tx ----------------------------------

  @Test
  void appliesValidConwayShapedDijkstraTransaction() {
    // The spent input is key-locked by the witness's own key hash; value conserves (1_170_000 in =
    // 1_000_000 out + 170_000 fee). The witness signs the EXACT body bytes' Blake2b-256 (the txid).
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = filled(29, 0x00);
    byte[] rawBody = conwayShapedBody(inputTxId, 0, address, 1_000_000, 170_000);
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, bodyId));

    Transaction.Input spent = new Transaction.Input(inputTxId, 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(spent, new UtxoEntry(1_170_000, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertDoesNotThrow(() -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  // ---- (-) missing input (UTXO) --------------------------------------------

  @Test
  void rejectsMissingInput() {
    // The spent input is not in the view -> BadInputsUTxO (UTXO rule).
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] inputTxId = filled(32, 0x09);
    byte[] address = filled(29, 0x00);
    byte[] rawBody = conwayShapedBody(inputTxId, 0, address, 1_000_000, 170_000);
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, bodyId));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(new HashMap<>()));
    assertThrows(
        ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  // ---- (-) missing / incorrect vkey witness (UTXOW) ------------------------

  @Test
  void rejectsMissingVkeyWitnessForKeyLockedInput() {
    // The input is key-locked by a DIFFERENT key hash than the (sole) present witness -> the UTXOW
    // completeness check fails (missing required vkey witness).
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential otherKey = Credential.keyHash(filled(28, 0x55)); // not the witness key's hash
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = filled(29, 0x00);
    byte[] rawBody = conwayShapedBody(inputTxId, 0, address, 1_000_000, 170_000);
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, bodyId)); // valid sig, wrong key

    Transaction.Input spent = new Transaction.Input(inputTxId, 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(spent, new UtxoEntry(1_170_000, otherKey, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertThrows(
        ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  @Test
  void rejectsIncorrectVkeyWitnessSignature() {
    // The witness key matches the key-locked input, but its signature is over a DIFFERENT id -> the
    // UTXOW vkey-signature check fails (invalid vkey witness).
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = filled(29, 0x00);
    byte[] rawBody = conwayShapedBody(inputTxId, 0, address, 1_000_000, 170_000);
    // sign the WRONG id (a different body's hash) so the Ed25519 verify fails over the real txid
    byte[] wrongId = Blake2b.hash256(new byte[] {0x7E});
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, wrongId));

    Transaction.Input spent = new Transaction.Input(inputTxId, 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(spent, new UtxoEntry(1_170_000, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertThrows(
        ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  // ---- (-) value not conserved ---------------------------------------------

  @Test
  void rejectsValueNotConserved() {
    // input 1_000_000 but produces 1_000_000 out + 170_000 fee = 1_170_000 -> not conserved.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = filled(29, 0x00);
    byte[] rawBody = conwayShapedBody(inputTxId, 0, address, 1_000_000, 170_000);
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, bodyId));

    Transaction.Input spent = new Transaction.Input(inputTxId, 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(spent, new UtxoEntry(1_000_000, payCred, MultiAsset.EMPTY)); // 170_000 short

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertThrows(
        ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  // ---- guards (body key 14) — Dijkstra increment 2 --------------------------

  /**
   * A Conway-shaped body {0: set[input], 1: [output], 2: fee} plus a key-14 {@code guards} value
   * (the verbatim guards CBOR, e.g. a {@code nonempty_set<addr_keyhash>} or {@code
   * nonempty_oset<credential>}). Keys stay in ascending order (0,1,2,14) as the wire requires.
   */
  private static byte[] bodyWithGuards(
      byte[] inputTxId, long index, byte[] address, long coin, long fee, byte[] guardsValueCbor) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0) // inputs
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1) // outputs
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2) // fee
        .writeUInt(fee)
        .writeUInt(14) // guards
        .writeEncoded(guardsValueCbor)
        .toByteArray();
  }

  /** A guards value = nonempty_set<addr_keyhash> with the one given key-hash. */
  private static byte[] keyHashGuards(byte[] keyHash) {
    return new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(keyHash).toByteArray();
  }

  /** A guards value = nonempty_oset<credential> with the one given script-hash credential. */
  private static byte[] scriptCredGuards(byte[] scriptHash) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2) // credential = [1, script_hash]
        .writeUInt(1)
        .writeBytes(scriptHash)
        .toByteArray();
  }

  /** A witness set carrying one vkey witness AND one native_script {0: [...], 1: [...]}. */
  private static byte[] vkeyAndNativeScriptWitnessSet(
      byte[] vkey, byte[] bodyId, byte[] nativeScriptCbor) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0) // vkey witnesses
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .writeUInt(1) // native_scripts
        .writeArrayHeader(1)
        .writeEncoded(nativeScriptCbor)
        .toByteArray();
  }

  /** native_script script_pubkey = [0, addr_keyhash]. */
  private static byte[] scriptPubkey(byte[] keyHash) {
    return new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(keyHash).toByteArray();
  }

  @Test
  void appliesGuardWhenKeyHashGuardVkeyWitnessIsPresent() {
    // (+) A Dijkstra tx with a KEY-HASH guard (body key 14) validates when the guard's vkey witness
    // is present — exactly like a Conway required_signer. The input is key-locked by the witness's
    // own key hash AND the same key is declared as a guard; both obligations are met by the one
    // witness.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] keyHash = Blake2b.hash224(vkey);
    Credential payCred = Credential.keyHash(keyHash);
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = filled(29, 0x00);
    byte[] rawBody =
        bodyWithGuards(inputTxId, 0, address, 1_000_000, 170_000, keyHashGuards(keyHash));
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, bodyId));

    Transaction.Input spent = new Transaction.Input(inputTxId, 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(spent, new UtxoEntry(1_170_000, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertDoesNotThrow(() -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  @Test
  void rejectsKeyHashGuardWhenItsRequiredSignatureIsMissing() {
    // (-) A KEY-HASH guard declares a DIFFERENT key than the one that witnesses the tx. The input
    // is
    // key-locked by the witness key (so the input obligation is met), but the guard's own required
    // signature is absent -> UTXOW completeness fails (missing required vkey witness).
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] otherGuardKeyHash = filled(28, 0x77); // a guard whose key never signs
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = filled(29, 0x00);
    byte[] rawBody =
        bodyWithGuards(inputTxId, 0, address, 1_000_000, 170_000, keyHashGuards(otherGuardKeyHash));
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, bodyId));

    Transaction.Input spent = new Transaction.Input(inputTxId, 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(spent, new UtxoEntry(1_170_000, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    // Reject for the RIGHT reason: the guard's required vkey witness is absent (UTXOW
    // completeness),
    // not because guards are still asserted out-of-scope.
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(
        e.getMessage().contains("missing required vkey witness"),
        "expected a UTXOW missing-witness rejection, was: " + e.getMessage());
  }

  @Test
  void appliesScriptHashGuardSatisfiedByNativeScriptInWitnessSet() {
    // (+) A SCRIPT-HASH guard names a native script's hash. The native script (a script_pubkey over
    // the witness key) is provided in the witness set and is satisfied by the present signer, so
    // the
    // guarding-script obligation is met (cardano-ledger GuardingPurpose). The spent input is
    // key-locked by the same witness key (so the input obligation is independently met).
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] keyHash = Blake2b.hash224(vkey);
    Credential payCred = Credential.keyHash(keyHash);
    byte[] nativeScript = scriptPubkey(keyHash); // satisfied iff this key signs
    byte[] scriptHash = NativeScript.hashOf(nativeScript);
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = filled(29, 0x00);
    byte[] rawBody =
        bodyWithGuards(inputTxId, 0, address, 1_000_000, 170_000, scriptCredGuards(scriptHash));
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyAndNativeScriptWitnessSet(vkey, bodyId, nativeScript));

    Transaction.Input spent = new Transaction.Input(inputTxId, 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(spent, new UtxoEntry(1_170_000, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertDoesNotThrow(() -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  @Test
  void rejectsScriptHashGuardWhenNativeScriptUnsatisfied() {
    // (-) A SCRIPT-HASH guard names a native script (script_pubkey over a key that is NOT the
    // witness key). The script is provided but cannot be satisfied — its required signer never
    // signs
    // -> the guarding native script is unsatisfied (UTXOW). The spent input is key-locked by the
    // witness key so the input obligation alone is met; the guard is the sole reason for rejection.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] keyHash = Blake2b.hash224(vkey);
    Credential payCred = Credential.keyHash(keyHash);
    byte[] unsignedKeyHash = filled(28, 0x66); // the script needs THIS key, which never signs
    byte[] nativeScript = scriptPubkey(unsignedKeyHash);
    byte[] scriptHash = NativeScript.hashOf(nativeScript);
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = filled(29, 0x00);
    byte[] rawBody =
        bodyWithGuards(inputTxId, 0, address, 1_000_000, 170_000, scriptCredGuards(scriptHash));
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyAndNativeScriptWitnessSet(vkey, bodyId, nativeScript));

    Transaction.Input spent = new Transaction.Input(inputTxId, 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(spent, new UtxoEntry(1_170_000, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    // Reject for the RIGHT reason: the guarding native script is present but not satisfied (its
    // required signer never signs) — a UTXOW native-script failure, not the deferral.
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(
        e.getMessage().contains("native script not satisfied"),
        "expected a UTXOW unsatisfied-native-script rejection, was: " + e.getMessage());
  }

  // ---- deferred Dijkstra-only features (assert-absent) ----------------------

  @Test
  void rejectsTransactionCarryingDeferredDijkstraFeature() {
    // Increment 1b validates only the Conway-shaped subset. A tx carrying a Dijkstra-only body key
    // (here direct_deposits, key 25 — a new conservation term we do not yet account) is rejected as
    // out-of-scope (assert-absent), never silently mis-validated. The conservation here would even
    // "balance" if the deposit were ignored, which is exactly the false-accept we must avoid.
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = filled(29, 0x00);
    byte[] depositAccount = filled(29, 0xE0);
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0) // inputs
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputTxId)
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2) // fee
            .writeUInt(170_000)
            .writeUInt(25) // direct_deposits = { reward_account => coin } — DEFERRED
            .writeMapHeader(1)
            .writeBytes(depositAccount)
            .writeUInt(2_000_000)
            .toByteArray();
    byte[] tx = standaloneTx(rawBody, emptyWitnessSet());

    Transaction.Input spent = new Transaction.Input(inputTxId, 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(spent, new UtxoEntry(1_170_000, null, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertThrows(
        ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }
}
