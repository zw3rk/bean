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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.NativeScript;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.io.IOException;
import java.io.UncheckedIOException;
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

  private static byte[] proposalBody(
      byte[] inputTxId, byte[] address, byte[] rewardAccount, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(fee)
        .writeUInt(20)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeBytes(rewardAccount)
        .writeArrayHeader(1)
        .writeUInt(6)
        .writeArrayHeader(2) // anchor: not optional (Procedures.hs:559-571)
        .writeText("u")
        .writeBytes(filled(32, 0x07))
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
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] rawBody = conwayShapedBody(inputTxId, 0, address, 1_000_000, 170_000);
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, bodyId));

    Transaction.Input spent = new Transaction.Input(inputTxId, 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(spent, new UtxoEntry(1_170_000, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertDoesNotThrow(() -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  @Test
  void proposalReturnAccountRequiresWiredRegisteredCertificateState() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    Credential returnCred = Credential.keyHash(filled(28, 0x5A));
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(returnCred.hash(), 0, rewardAccount, 1, 28);
    byte[] inputTxId = filled(32, 0x5B);
    byte[] rawBody = proposalBody(inputTxId, com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), rewardAccount, 1_000, 0);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, Blake2b.hash256(rawBody)));
    Transaction.Input spent = new Transaction.Input(inputTxId, 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(spent, new UtxoEntry(1_000, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator missing = new DijkstraLedgerValidator(viewOf(utxo));
    missing.requireCertState();
    assertThrows(
        ValidationException.class,
        () -> missing.validate(DijkstraTx.decodeTransaction(tx)),
        "the ledger-bearing profile must fail closed before proposal validation without cert"
            + " state");

    DijkstraLedgerValidator registered = new DijkstraLedgerValidator(viewOf(utxo));
    registered.setCertState(CertState.EMPTY.registerStakeKey(returnCred, 0));
    registered.requireCertState();
    assertDoesNotThrow(
        () -> registered.validate(DijkstraTx.decodeTransaction(tx)),
        "a wired registered return account remains live on the Dijkstra projection");
  }

  // ---- (-) missing input (UTXO) --------------------------------------------

  @Test
  void rejectsMissingInput() {
    // The spent input is not in the view -> BadInputsUTxO (UTXO rule).
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] inputTxId = filled(32, 0x09);
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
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
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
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
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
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
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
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
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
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
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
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
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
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
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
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

  // ---- sub_transactions (body key 23) — Dijkstra increment 3 ----------------

  /**
   * A {@code sub_transaction_body} — the strict subset map the CDDL allows (no fee key 2, no
   * collateral 13/16/17, no nested 23). Here the minimal {0: set[input], 1: [output]} form: a
   * sub-tx carries inputs + outputs but never a fee (the fee is the parent's, accounted at the
   * aggregate). Keys stay in ascending order as the wire requires.
   */
  private static byte[] subTransactionBody(
      byte[] inputTxId, long index, byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0) // inputs
        .writeTag(258)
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
        .toByteArray();
  }

  /** Wrap a sub_transaction_body + witness set + nil aux into a {@code sub_transaction}. */
  private static byte[] subTransaction(byte[] subBody, byte[] subWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(subBody)
        .writeEncoded(subWits)
        .writeNull()
        .toByteArray();
  }

  /**
   * A parent body {0: inputs, 1: outputs, 2: fee, 23: sub_transactions} where key 23 is the
   * non-empty ordered set carrying the one given (already-encoded) {@code sub_transaction}.
   */
  private static byte[] bodyWithSubTransaction(
      byte[] inputTxId, long index, byte[] address, long coin, long fee, byte[] subTx) {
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
        .writeUInt(2) // fee (the SINGLE fee — covers the whole hierarchy)
        .writeUInt(fee)
        .writeUInt(23) // sub_transactions = nonempty_oset<sub_transaction>
        .writeTag(258)
        .writeArrayHeader(1)
        .writeEncoded(subTx)
        .toByteArray();
  }

  @Test
  void appliesTransactionWithOneSubTransactionWhenAggregateConserves() {
    // (+) Parent spends in0 (1_000_000) -> out 800_000 + fee 200_000. A sub-tx spends in1
    // (500_000) -> out 500_000 (no sub-tx fee). The AGGREGATE conserves:
    //   consumed = 1_000_000 + 500_000 = 1_500_000
    //   produced = 800_000 + 500_000 (outputs) + 200_000 (the single parent fee) = 1_500_000
    // Each level is key-locked by the same witness key and self-witnessed over its own body id.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2);

    byte[] subBody = subTransactionBody(subIn, 0, address, 500_000);
    byte[] subBodyId = Blake2b.hash256(subBody);
    byte[] subTx = subTransaction(subBody, vkeyWitnessSet(vkey, subBodyId));

    byte[] rawBody = bodyWithSubTransaction(parentIn, 0, address, 800_000, 200_000, subTx);
    byte[] parentId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, parentId));

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(parentIn, 0), new UtxoEntry(1_000_000, payCred, MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(subIn, 0), new UtxoEntry(500_000, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertDoesNotThrow(() -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  @Test
  void rejectsWhenAggregateDoesNotConserve() {
    // (-) Same as above but the sub-tx OVER-produces (out 600_000 from a 500_000 input):
    //   consumed = 1_000_000 + 500_000 = 1_500_000
    //   produced = 800_000 + 600_000 + 200_000 = 1_600_000 -> not conserved at the aggregate.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2);

    byte[] subBody = subTransactionBody(subIn, 0, address, 600_000); // 100_000 too much
    byte[] subBodyId = Blake2b.hash256(subBody);
    byte[] subTx = subTransaction(subBody, vkeyWitnessSet(vkey, subBodyId));

    byte[] rawBody = bodyWithSubTransaction(parentIn, 0, address, 800_000, 200_000, subTx);
    byte[] parentId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, parentId));

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(parentIn, 0), new UtxoEntry(1_000_000, payCred, MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(subIn, 0), new UtxoEntry(500_000, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(
        e.getMessage().contains("not conserved"),
        "expected an aggregate value-conservation rejection, was: " + e.getMessage());
  }

  @Test
  void rejectsWhenSubTransactionInputIsMissing() {
    // (-) The sub-tx spends an input that is NOT in the view -> the sub-tx's own UTXO check
    // (BadInputsUTxO) fails. The parent input is present and conserves on its own, so the only
    // reason for rejection is the sub-tx's missing input.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2); // never added to the view

    byte[] subBody = subTransactionBody(subIn, 0, address, 500_000);
    byte[] subBodyId = Blake2b.hash256(subBody);
    byte[] subTx = subTransaction(subBody, vkeyWitnessSet(vkey, subBodyId));

    byte[] rawBody = bodyWithSubTransaction(parentIn, 0, address, 800_000, 200_000, subTx);
    byte[] parentId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, parentId));

    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(
            new Transaction.Input(parentIn, 0),
            new UtxoEntry(1_000_000, payCred, MultiAsset.EMPTY)); // only the parent input
    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertThrows(
        ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  /** Load a binary test resource from the classpath. */
  private static byte[] resource(String path) {
    try (var in = DijkstraLedgerValidatorTest.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource " + path);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Test
  void goldenSubTransactionsAndDepositsAreNoLongerTheDeferralReason() {
    // The upstream golden carries sub_transactions (key 23), direct_deposits (key 25) and
    // account_balance_intervals (key 26, at both the top level and inside its sub-tx). Increment 3
    // lifted the sub_transactions assert-absent; increment 4 lifts the 25/26 ones (decoded + the
    // enforceable checks applied). So NONE of 23/25/26 is the deferral reason any more. The
    // golden's
    // witness set carries a Dijkstra guarding redeemer (redeemer_tag 6), which the single W42
    // witness decoder types and the validator judges — so the golden is judged (and refused here
    // on its credential-keyed intervals), never deferred for 23/25/26. This pins that the
    // increment-4 lift is real.
    byte[] tx = resource("/golden/dijkstra-tx.cbor");
    DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42);
    assertTrue(decoded.witnessSet().isPresent(), "the guarding redeemer is typed, not deferred");
    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(new HashMap<>()));
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> validator.validate(decoded));
    assertTrue(
        !e.getMessage().contains("sub_transactions (body key 23)")
            && !e.getMessage().contains("direct_deposits (body key 25)")
            && !e.getMessage().contains("account_balance_intervals (body key 26)"),
        "23/25/26 must no longer be the deferral reason, was: " + e.getMessage());
    assertTrue(
        e.getMessage().contains("account_balance_intervals")
            && e.getMessage().contains("credential"),
        "the golden is refused on its credential-keyed intervals, was: " + e.getMessage());
  }

  @Test
  void rejectsWhenSubTransactionInputIsUnwitnessed() {
    // (-) The sub-tx's input is key-locked by a DIFFERENT key than the one that witnesses the
    // sub-tx, so the sub-tx's own UTXOW completeness check fails (missing required vkey witness).
    // The parent is fully valid; the sub-tx's witnessing is the sole reason for rejection.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    Credential otherKey = Credential.keyHash(filled(28, 0x55)); // sub-tx input locked by this
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2);

    byte[] subBody = subTransactionBody(subIn, 0, address, 500_000);
    byte[] subBodyId = Blake2b.hash256(subBody);
    byte[] subTx = subTransaction(subBody, vkeyWitnessSet(vkey, subBodyId)); // signs, wrong key

    byte[] rawBody = bodyWithSubTransaction(parentIn, 0, address, 800_000, 200_000, subTx);
    byte[] parentId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, parentId));

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(parentIn, 0), new UtxoEntry(1_000_000, payCred, MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(subIn, 0), new UtxoEntry(500_000, otherKey, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertThrows(
        ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  @Test
  void rejectsCrossLevelDoubleSpend() {
    // (-) The sub-tx spends the SAME input as the parent. cardano-ledger applies sub-txs to a
    // working UTxO first, so the parent's later spend of an already-spent input fails
    // (SubUtxo.hs:253 / Utxo.hs:369-370 — "prevents double-spend with subtxs"). Both inputs resolve
    // in the view, so the only reason for rejection is the cross-level double-spend.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] shared = filled(32, 0xA1); // spent by BOTH the parent and the sub-tx

    byte[] subBody = subTransactionBody(shared, 0, address, 500_000);
    byte[] subBodyId = Blake2b.hash256(subBody);
    byte[] subTx = subTransaction(subBody, vkeyWitnessSet(vkey, subBodyId));

    byte[] rawBody = bodyWithSubTransaction(shared, 0, address, 800_000, 200_000, subTx);
    byte[] parentId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, parentId));

    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(
            new Transaction.Input(shared, 0), new UtxoEntry(1_300_000, payCred, MultiAsset.EMPTY));
    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(
        e.getMessage().contains("double-spend"),
        "expected a cross-level double-spend rejection, was: " + e.getMessage());
  }

  // ---- required_top_level_guards (sub-tx body key 24) — SubMalformedGuardDatums subset ----------

  /**
   * A {@code sub_transaction_body} {0: inputs, 1: outputs, 24: required_top_level_guards} where key
   * 24 holds one {@code credential => plutus_data/nil} entry (the credential + the raw datum value
   * CBOR, or {@code null} for nil). Keys stay in ascending wire order (0,1,24).
   */
  private static byte[] subTransactionBodyWithGuardDatum(
      byte[] inputTxId,
      long index,
      byte[] address,
      long coin,
      int credentialType,
      byte[] credHash,
      byte[] datumValueOrNull) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(3)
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
            .writeUInt(24) // required_top_level_guards = { credential => plutus_data/nil }
            .writeMapHeader(1)
            .writeArrayHeader(2) // credential = [type, hash]
            .writeUInt(credentialType)
            .writeBytes(credHash);
    if (datumValueOrNull == null) {
      w.writeNull();
    } else {
      w.writeEncoded(datumValueOrNull);
    }
    return w.toByteArray();
  }

  @Test
  void appliesSubTransactionWhoseKeyHashGuardCarriesNilDatum() {
    // (+) A sub-tx's required_top_level_guards (key 24) names a KEY-HASH credential with a NIL
    // datum
    // — well-formed (a key-hash guard is not a Plutus script, so it consumes no datum). The
    // aggregate conserves and each level is self-witnessed, so the tx PASSES.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2);

    // The required guard is the signing key's hash, which the parent lists in its own guards (key
    // 14) and signs for: a required guard the parent does not list is MissingRequiredGuards
    // (Utxow.hs:309-314 at a8202cd7f3), which is not what this test is about.
    byte[] guardKeyHash = Blake2b.hash224(vkey);
    byte[] subBody =
        subTransactionBodyWithGuardDatum(subIn, 0, address, 500_000, 0, guardKeyHash, null);
    byte[] subBodyId = Blake2b.hash256(subBody);
    byte[] subTx = subTransaction(subBody, vkeyWitnessSet(vkey, subBodyId));

    byte[] rawBody =
        bodyWithSubTransactionAndKeyHashGuard(
            parentIn, 0, address, 800_000, 200_000, subTx, guardKeyHash);
    byte[] parentId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, parentId));

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(parentIn, 0), new UtxoEntry(1_000_000, payCred, MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(subIn, 0), new UtxoEntry(500_000, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertDoesNotThrow(() -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  /**
   * {@link #bodyWithSubTransaction} with a {@code guards} (key 14) set holding the one bare {@code
   * addr_keyhash} {@code guardKeyHash}: keys 0, 1, 2, 14, 23 in ascending order.
   */
  private static byte[] bodyWithSubTransactionAndKeyHashGuard(
      byte[] inputTxId,
      long index,
      byte[] address,
      long coin,
      long fee,
      byte[] subTx,
      byte[] guardKeyHash) {
    return new CborWriter()
        .writeMapHeader(5)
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
        .writeUInt(14) // guards = nonempty_set<addr_keyhash>
        .writeTag(258)
        .writeArrayHeader(1)
        .writeBytes(guardKeyHash)
        .writeUInt(23) // sub_transactions
        .writeTag(258)
        .writeArrayHeader(1)
        .writeEncoded(subTx)
        .toByteArray();
  }

  @Test
  void rejectsSubTransactionWhoseKeyHashGuardCarriesADatum() {
    // (-) A sub-tx's required_top_level_guards names a KEY-HASH credential with a NON-NIL datum.
    // That is SubMalformedGuardDatums (validateGuardDatums: a key-hash guard must carry no datum) —
    // the one branch bean can decide with no state. Everything else is valid, so the malformed
    // datum
    // is the sole reason for rejection.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2);

    byte[] datum = new CborWriter().writeUInt(7).toByteArray(); // a non-nil plutus_data (big_int)
    byte[] subBody =
        subTransactionBodyWithGuardDatum(subIn, 0, address, 500_000, 0, filled(28, 0x24), datum);
    byte[] subBodyId = Blake2b.hash256(subBody);
    byte[] subTx = subTransaction(subBody, vkeyWitnessSet(vkey, subBodyId));

    byte[] rawBody = bodyWithSubTransaction(parentIn, 0, address, 800_000, 200_000, subTx);
    byte[] parentId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, parentId));

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(parentIn, 0), new UtxoEntry(1_000_000, payCred, MultiAsset.EMPTY));
    utxo.put(new Transaction.Input(subIn, 0), new UtxoEntry(500_000, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(
        e.getMessage().contains("SubMalformedGuardDatums"),
        "expected a SubMalformedGuardDatums rejection, was: " + e.getMessage());
  }

  // ---- direct_deposits (body key 25) — Dijkstra increment 4 -----------------

  /**
   * A Conway-shaped body {0: inputs, 1: outputs, 2: fee} plus a key-25 {@code direct_deposits}
   * value (a {@code {+ reward_account => coin}} map). Keys stay in ascending wire order (0,1,2,25).
   */
  private static byte[] bodyWithDirectDeposits(
      byte[] inputTxId,
      long index,
      byte[] address,
      long coin,
      long fee,
      byte[] depositAccount,
      long depositCoin) {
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
        .writeUInt(25) // direct_deposits = { reward_account => coin }
        .writeMapHeader(1)
        .writeBytes(depositAccount)
        .writeUInt(depositCoin)
        .toByteArray();
  }

  /** A 29-byte reward account whose header byte's low nibble carries the given network id. */
  private static byte[] rewardAccount(int networkId, int fillTail) {
    byte[] a = filled(29, fillTail);
    a[0] = (byte) (0xE0 | (networkId & 0x0F)); // stake key-hash header (type 0xE) ‖ network nibble
    return a;
  }

  @Test
  void appliesTransactionWithDirectDepositsWhenConwayShapeConservesAndNetworkMatches() {
    // (+) direct_deposits (key 25) is NOT a value-conservation term in Dijkstra (confirmed against
    // UTxO.hs: getConsumedDijkstraValue / dijkstraProducedValue never reference it). So a tx that
    // conserves on its Conway shape (1_170_000 in = 1_000_000 out + 170_000 fee) and whose deposit
    // reward account is on the expected network PASSES — the deposit coin is applied to account
    // state by the post-UTXO update, not balanced against the tx value. With no network configured
    // (bare path), the network check is skipped, so this passes regardless.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] depositAccount = rewardAccount(0, 0xE0);
    byte[] rawBody =
        bodyWithDirectDeposits(
            inputTxId, 0, address, 1_000_000, 170_000, depositAccount, 2_000_000);
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, bodyId));

    Transaction.Input spent = new Transaction.Input(inputTxId, 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(spent, new UtxoEntry(1_170_000, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertDoesNotThrow(() -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  @Test
  void rejectsDirectDepositRewardAccountOnWrongNetwork() {
    // (-) The only phase-1 UTXO-rule check Dijkstra adds for direct_deposits is the reward-account
    // network-id check (validateWrongNetworkInDirectDeposit / WrongNetworkInDirectDeposit). With
    // the
    // expected network set to 0 (testnet) and the deposit reward account on network 1 (mainnet),
    // the
    // tx is rejected for THAT reason — not the old deferral.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00); // header byte 0x00 -> network 0, matches expected
    byte[] depositAccount = rewardAccount(1, 0xE1); // network 1 -> WRONG vs expected 0
    byte[] rawBody =
        bodyWithDirectDeposits(
            inputTxId, 0, address, 1_000_000, 170_000, depositAccount, 2_000_000);
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, bodyId));

    Transaction.Input spent = new Transaction.Input(inputTxId, 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(spent, new UtxoEntry(1_170_000, payCred, MultiAsset.EMPTY));

    // networkId = 0 enables the reward-account network check.
    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo), null, 0);
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
    assertTrue(
        e.getMessage().contains("direct deposit") && e.getMessage().contains("wrong network"),
        "expected a WrongNetworkInDirectDeposit rejection, was: " + e.getMessage());
  }

  // ---- account_balance_intervals (body key 26) — Dijkstra increment 4 -------

  @Test
  void appliesTransactionWithWellFormedAccountBalanceInterval() {
    // (+) account_balance_intervals (key 26): the balance-bound check is state-dependent AND NOT
    // yet
    // enforced even by the reference ledger (no UTXO/SubUtxo/Utxos TransitionRule reads it at the
    // pinned commit — only a PlutusV1-V3 context guard does). bean enforces only the interval's
    // STRUCTURAL validity (well-formed 2-element interval, both bounds not nil) and defers the
    // balance-bound check. So a Conway-shape-conserving tx carrying a WELL-FORMED interval PASSES.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] intervalCred = filled(28, 0x1A);
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputTxId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(170_000)
            .writeUInt(26) // account_balance_intervals = { credential => [lower, upper) }
            .writeMapHeader(1)
            .writeArrayHeader(2) // credential = [0, key-hash]
            .writeUInt(0)
            .writeBytes(intervalCred)
            .writeArrayHeader(2) // [1_000_000, nil] — lower-bound-only, well-formed
            .writeUInt(1_000_000)
            .writeNull()
            .toByteArray();
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, bodyId));

    Transaction.Input spent = new Transaction.Input(inputTxId, 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(spent, new UtxoEntry(1_170_000, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertDoesNotThrow(() -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  @Test
  void rejectsMalformedAccountBalanceInterval() {
    // (-) A structurally MALFORMED interval — both bounds nil — is the one part of key 26 bean can
    // enforce without account state (the upstream "Both interval bounds cannot be nil." invariant).
    // The validator decodes the typed intervals and rejects the malformed one (not a deferral).
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] intervalCred = filled(28, 0x1A);
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputTxId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(170_000)
            .writeUInt(26)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(intervalCred)
            .writeArrayHeader(2) // [nil, nil] — FORBIDDEN
            .writeNull()
            .writeNull()
            .toByteArray();
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, bodyId));

    Transaction.Input spent = new Transaction.Input(inputTxId, 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(spent, new UtxoEntry(1_170_000, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    assertThrows(
        RuntimeException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
  }

  // ---- deferred witness-set novelties — recognised + explicitly deferred (increment 2/7) --------

  /** A native_script script_require_guard arm = [6, credential] = [6, [1, script_hash]]. */
  private static byte[] scriptRequireGuard(byte[] scriptHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(6) // script_require_guard tag
        .writeArrayHeader(2) // credential = [1, script_hash]
        .writeUInt(1)
        .writeBytes(scriptHash)
        .toByteArray();
  }

  @Test
  void aTransactionWhoseWitnessSetCarriesScriptRequireGuardArmIsJudgedNotDeferred() {
    // T14: a witness set carrying the Dijkstra script_require_guard native arm (tag 6) is typed at
    // decoder version 12 (Scripts.hs:292-315 at a8202cd7f3), so the validator no longer defers the
    // transaction: it runs the rules. Here the witness set lacks the spent input's vkey witness, so
    // the rules refuse it, and the refusal is not the deferral. Satisfaction of the arm against the
    // body's guards is Regression_t14_require_guard_native_script.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] rawBody = conwayShapedBody(inputTxId, 0, address, 1_000_000, 170_000);
    // a witness set with a single native_scripts entry = the script_require_guard arm
    byte[] rawWits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(1) // native_scripts
            .writeArrayHeader(1)
            .writeEncoded(scriptRequireGuard(filled(28, 0xAA)))
            .toByteArray();
    byte[] tx = standaloneTx(rawBody, rawWits);

    Transaction.Input spent = new Transaction.Input(inputTxId, 0);
    Map<Transaction.Input, UtxoEntry> utxo =
        utxoWith(spent, new UtxoEntry(1_170_000, payCred, MultiAsset.EMPTY));

    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(utxo));
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> validator.validate(DijkstraTx.decodeTransaction(tx)));
    assertFalse(
        e.getMessage().contains("deferred"),
        "the script_require_guard arm is no longer deferred, was: " + e.getMessage());
  }
}
