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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * <b>L-SLOT</b> — the Dijkstra validator must be given the ledger environment's slot and must run
 * the validity-interval rule with it, at <b>every</b> level.
 *
 * <p>{@code DijkstraLedgerValidator.validate} took no slot at all. The single-level path reaches
 * Conway's {@code applyTransaction}, which does not run {@code requireValidityInterval} (only the
 * BLOCK path's {@code applyBlockTransaction} does, and Dijkstra does not use it), and the
 * hierarchical path never reaches {@code applyTransaction} in the first place. So bean's Dijkstra
 * decide path — Gate B, the one thing that decides what bean VOTES for on magic-164 — admitted
 * expired and not-yet-valid transactions. The Conway mempool does check this ({@code
 * Mempool#requireValidityInterval}), so it was a dual-path gap, not a missing rule.
 *
 * <p>The rule and its slot are the reference's, at both pins:
 *
 * <ul>
 *   <li>{@code 1587f21a}, {@code Dijkstra/Rules/Utxo.hs:374} — {@code runTest $
 *       Allegra.validateOutsideValidityIntervalUTxO slot txBody}, the first check of {@code
 *       dijkstraUtxoTransition}, with {@code slot} from {@code UtxoEnv};
 *   <li>{@code 1587f21a}, {@code Dijkstra/Rules/SubUtxo.hs:232} (and {@code 9edd1c66} SubUtxo.hs:238)
 *       — the same call, first, in {@code dijkstraSubUtxoTransition}, with {@code slot} from {@code
 *       SubUtxoEnv}. Its failure has its own constructor, {@code
 *       SubOutsideValidityIntervalUTxO}.
 * </ul>
 *
 * It is therefore <b>not</b> generation-dependent and is not gated on {@code LeiosPrototype}. A
 * {@code sub_transaction_body} may carry keys 3 and 8 — only 2/13/16/17/23 are refused there by
 * presence — so the sub-level case below is a reachable shape, not a hypothetical one.
 *
 * <p><b>Teeth:</b> delete the three {@code requireValidityInterval} calls from {@code
 * DijkstraLedgerValidator} and every negative here stops failing.
 */
final class Regression_lslot_dijkstra_validity_interval {

  private static final byte[] SEED = filled(32, 0x42);

  /** The EB/RB slot Gate B judges a closure at. */
  private static final long NOW = 81_117;

  private static final byte[] INPUT_A = filled(32, 0xA1);
  private static final byte[] INPUT_B = filled(32, 0xB2);

  // ---- (−) standalone: invalid_hereafter (key 3) ------------------------------

  @Test
  void expiredStandaloneTransactionIsRejected() {
    byte[] tx = standalone(Map.of(3, uint(NOW))); // invalid_hereafter == NOW

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator().validate(DijkstraTx.decodeTransaction(tx), NOW),
            "slot >= invalid_hereafter is OutsideValidityIntervalUTxO, not an admission");

    assertTrue(
        e.getMessage().contains("tx expired"),
        "expected the expiry rejection, was: " + e.getMessage());
    ConwayApplyTxErr structured =
        e.structuredError().orElseThrow(() -> new AssertionError("no structured reject reason"));
    ConwayApplyTxErr.OutsideValidityInterval outside =
        assertInstanceOf(ConwayApplyTxErr.OutsideValidityInterval.class, structured);
    assertEquals(
        NOW, outside.currentSlot(), "the reject reason carries the slot it was judged at");
  }

  @Test
  void aTransactionExpiringOneSlotLaterIsAccepted() {
    byte[] tx = standalone(Map.of(3, uint(NOW + 1)));
    assertDoesNotThrow(
        () -> validator().validate(DijkstraTx.decodeTransaction(tx), NOW),
        "the interval is half-open: slot < invalid_hereafter is still valid (no false-reject)");
  }

  // ---- (−) standalone: invalid_before (key 8) ---------------------------------

  @Test
  void notYetValidStandaloneTransactionIsRejected() {
    byte[] tx = standalone(Map.of(8, uint(NOW + 1))); // invalid_before in the future

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator().validate(DijkstraTx.decodeTransaction(tx), NOW));
    assertTrue(
        e.getMessage().contains("tx not yet valid"),
        "expected the not-yet-valid rejection, was: " + e.getMessage());
  }

  @Test
  void aSlotInsideTheIntervalIsAccepted() {
    byte[] tx = standalone(Map.of(8, uint(NOW - 10), 3, uint(NOW + 10)));
    assertDoesNotThrow(
        () -> validator().validate(DijkstraTx.decodeTransaction(tx), NOW),
        "invalid_before <= slot < invalid_hereafter is valid");
  }

  // ---- the bare (no-slot) path is deliberately unchanged ----------------------

  @Test
  void theNoSlotOverloadStillHasNoNow() {
    byte[] tx = standalone(Map.of(3, uint(NOW)));
    assertDoesNotThrow(
        () -> validator().validate(DijkstraTx.decodeTransaction(tx)),
        "validate(decoded) has no slot context, so the rule cannot run — the fixture path stays"
            + " exactly as it was; every production caller passes a slot");
  }

  // ---- (−) hierarchy: the rule binds at the parent AND at every sub level -----

  @Test
  void anExpiredParentLevelIsRejected() {
    byte[] tx = hierarchy(Map.of(3, uint(NOW)), Map.of());

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator().validate(DijkstraTx.decodeTransaction(tx), NOW),
            "dijkstraUtxoTransition runs the interval rule on the top level of a hierarchy too");
    assertTrue(
        e.getMessage().contains("tx expired"),
        "expected the expiry rejection, was: " + e.getMessage());
  }

  @Test
  void anExpiredSubLevelIsRejected() {
    byte[] tx = hierarchy(Map.of(), Map.of(3, uint(NOW)));

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator().validate(DijkstraTx.decodeTransaction(tx), NOW),
            "SubUtxo.hs:232 runs validateOutsideValidityIntervalUTxO on every sub level, against"
                + " the same environment slot");
    assertTrue(
        e.getMessage().contains("tx expired"),
        "expected the expiry rejection at the sub level, was: " + e.getMessage());
  }

  @Test
  void aNotYetValidSubLevelIsRejected() {
    byte[] tx = hierarchy(Map.of(), Map.of(8, uint(NOW + 1)));

    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator().validate(DijkstraTx.decodeTransaction(tx), NOW));
    assertTrue(
        e.getMessage().contains("tx not yet valid"),
        "expected the not-yet-valid rejection at the sub level, was: " + e.getMessage());
  }

  // ---- (+) a hierarchy inside the interval at every level still passes --------

  @Test
  void aHierarchyInsideTheIntervalStillPasses() {
    byte[] tx = hierarchy(Map.of(8, uint(NOW - 5), 3, uint(NOW + 5)), Map.of(3, uint(NOW + 5)));
    assertDoesNotThrow(
        () -> validator().validate(DijkstraTx.decodeTransaction(tx), NOW),
        "the added rule must not cost a well-formed hierarchy (no false-reject)");
  }

  // ---- fixtures ---------------------------------------------------------------

  /** Bare validation (no pparams, no network) over {@code A} and {@code B}, 2 ada each. */
  private static DijkstraLedgerValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(INPUT_A, 0), new UtxoEntry(2_000_000, payCred(), MultiAsset.EMPTY));
    utxo.put(
        new Transaction.Input(INPUT_B, 0), new UtxoEntry(2_000_000, payCred(), MultiAsset.EMPTY));
    return new DijkstraLedgerValidator(input -> Optional.ofNullable(utxo.get(input)));
  }

  /**
   * A standalone Dijkstra transaction spending {@code A}: {@code 2_000_000 in == 1_800_000 out +
   * 200_000 fee}, plus whatever validity keys the case adds.
   */
  private static byte[] standalone(Map<Integer, byte[]> extraBodyKeys) {
    Map<Integer, byte[]> fields = new HashMap<>(extraBodyKeys);
    fields.put(0, inputSet(INPUT_A, 0));
    fields.put(1, outputs(txOut(1_800_000)));
    fields.put(2, uint(200_000));
    byte[] rawBody = body(fields);
    return tx3(rawBody, vkeyWitnessSet(Blake2b.hash256(rawBody)));
  }

  /**
   * A hierarchy whose parent spends {@code B} and whose single sub level spends {@code A}:
   * {@code 2_000_000 + 2_000_000 in == 1_800_000 + 2_000_000 out + 200_000 fee}.
   */
  private static byte[] hierarchy(
      Map<Integer, byte[]> parentExtras, Map<Integer, byte[]> subExtras) {
    Map<Integer, byte[]> subFields = new HashMap<>(subExtras);
    subFields.put(0, inputSet(INPUT_A, 0));
    subFields.put(1, outputs(txOut(2_000_000)));
    byte[] rawSubBody = body(subFields);
    byte[] sub = tx3(rawSubBody, vkeyWitnessSet(Blake2b.hash256(rawSubBody)));

    Map<Integer, byte[]> parentFields = new HashMap<>(parentExtras);
    parentFields.put(0, inputSet(INPUT_B, 0));
    parentFields.put(1, outputs(txOut(1_800_000)));
    parentFields.put(2, uint(200_000));
    parentFields.put(23, subTransactionSet(List.of(sub)));
    byte[] rawBody = body(parentFields);
    return tx3(rawBody, vkeyWitnessSet(Blake2b.hash256(rawBody)));
  }

  // ---- CBOR ---------------------------------------------------------------------

  /** An ascending-key body map, as the Dijkstra CDDL requires. */
  private static byte[] body(Map<Integer, byte[]> fields) {
    Map<Integer, byte[]> ascending = new java.util.TreeMap<>(fields);
    CborWriter w = new CborWriter().writeMapHeader(ascending.size());
    for (Map.Entry<Integer, byte[]> field : ascending.entrySet()) {
      w.writeUInt(field.getKey()).writeEncoded(field.getValue());
    }
    return w.toByteArray();
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  private static byte[] inputSet(byte[] txId, long index) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txId)
        .writeUInt(index)
        .toByteArray();
  }

  private static byte[] outputs(byte[] out) {
    return new CborWriter().writeArrayHeader(1).writeEncoded(out).toByteArray();
  }

  private static byte[] txOut(long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address())
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] subTransactionSet(List<byte[]> subTransactions) {
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(subTransactions.size());
    for (byte[] subTransaction : subTransactions) {
      w.writeEncoded(subTransaction);
    }
    return w.toByteArray();
  }

  private static byte[] tx3(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(SEED))
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  /** A key-locked enterprise address on the testnet, so every level needs its own witness. */
  private static byte[] address() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
    return addr;
  }

  private static Credential payCred() {
    return Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
