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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * D-POP — the tag-19 {@code bls_key_registration_cert} proof of possession was verified only in
 * Gate B ({@code DijkstraLedgerValidator}). {@link LedgerValidator} — the mempool's admission path
 * and the follow's block-apply path — never looked at it, so the mempool admitted, diffused and
 * packed a registration the network refuses ({@code BlsKeyPossessionProofInvalidPOOL}, a
 * transaction failure since cardano-ledger #6048), and the follow stored the key unverified.
 *
 * <p>Upstream the rule lives in {@code CERTS}, which {@code LEDGER} runs only for {@code IsValid
 * True} (Conway {@code Rules/Ledger.hs:361}; Dijkstra {@code Rules/Ledger.hs:392}). So the block
 * path must enforce it on a chain-valid transaction and must NOT on a chain-invalid one — that
 * would be stricter than the network.
 *
 * <p>The verifier is a stub that accepts exactly {@link #GOOD_POP}; the real, generation-aware BLS
 * predicate is pinned in {@code node-app}.
 */
final class Regression_dpop_possession_proof_on_every_path {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);

  /** The pool cold key is the witness key, so the certificate's witness need is satisfied. */
  private static final byte[] POOL_ID = Blake2b.hash224(VKEY);

  private static final byte[] BLS_PUBKEY = filled(96, 0xBB);
  private static final byte[] GOOD_POP = filled(48, 0xCC);
  private static final byte[] BAD_POP = filled(48, 0xDD);
  private static final byte[] INPUT_TX = filled(32, 0xAB);

  private static final LeiosKeyRegistrationRule.PossessionProofVerifier ONLY_GOOD =
      (key, pop) -> Arrays.equals(key, BLS_PUBKEY) && Arrays.equals(pop, GOOD_POP);

  @AfterEach
  void uninstall() {
    LeiosKeyRegistrationRule.resetForTesting();
  }

  // ---- mempool admission ------------------------------------------------------------------------

  @Test
  void admissionRejectsAnInvalidProof() {
    LeiosKeyRegistrationRule.install(ONLY_GOOD);
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator().applyTransaction(tx(BAD_POP), wits(BAD_POP)));
    assertTrue(e.getMessage().contains("BlsKeyPossessionProofInvalidPOOL"), e.getMessage());
  }

  @Test
  void admissionAcceptsAValidProof() {
    LeiosKeyRegistrationRule.install(ONLY_GOOD);
    assertDoesNotThrow(() -> validator().applyTransaction(tx(GOOD_POP), wits(GOOD_POP)));
  }

  @Test
  void theMempoolRejectsAnInvalidProof() {
    // The Mempool builds its own LedgerValidator: only the process-wide seam can reach it.
    LeiosKeyRegistrationRule.install(ONLY_GOOD);
    Mempool.Result bad = mempoolAtADijkstraTip().admit(standalone(BAD_POP), true);
    Mempool.Rejected rejected = assertInstanceOf(Mempool.Rejected.class, bad);
    assertTrue(rejected.reason().contains("BlsKeyPossessionProofInvalidPOOL"), rejected.reason());
    assertInstanceOf(
        Mempool.Accepted.class, mempoolAtADijkstraTip().admit(standalone(GOOD_POP), true));
  }

  /**
   * A mempool at protocol major 12. Below decoder version 12 a tag-19 certificate does not decode
   * (X23), so the mempool reads one, and runs its rule, only at a Dijkstra tip.
   */
  private static Mempool mempoolAtADijkstraTip() {
    Mempool mempool = new Mempool(utxo(), null, -1, 1 << 20);
    mempool.setProtocolMajor(12);
    return mempool;
  }

  @Test
  void aValidatorsOwnVerifierTakesPrecedence() {
    LeiosKeyRegistrationRule.install((key, pop) -> true);
    LedgerValidator v = validator();
    v.setLeiosPossessionProofVerifier(ONLY_GOOD);
    assertThrows(ValidationException.class, () -> v.applyTransaction(tx(BAD_POP), wits(BAD_POP)));
  }

  @Test
  void withNoVerifierTheProofCheckIsSkippedNotFailed() {
    // Fail-open, as Gate B has always been: an unwired process must not reject every valid key.
    assertDoesNotThrow(() -> validator().applyTransaction(tx(BAD_POP), wits(BAD_POP)));
  }

  // ---- block apply ------------------------------------------------------------------------------

  @Test
  void blockApplyRejectsAnInvalidProofOnAChainValidTransaction() {
    LeiosKeyRegistrationRule.install(ONLY_GOOD);
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator().applyBlockTransaction(blockTx(BAD_POP, true), 100));
    assertTrue(e.getMessage().contains("BlsKeyPossessionProofInvalidPOOL"), e.getMessage());
  }

  @Test
  void blockApplyAcceptsAValidProof() {
    LeiosKeyRegistrationRule.install(ONLY_GOOD);
    assertDoesNotThrow(() -> validator().applyBlockTransaction(blockTx(GOOD_POP, true), 100));
  }

  @Test
  void blockApplyDoesNotJudgeTheProofOfAChainInvalidTransaction() {
    // CERTS does not run for IsValid False, so the network accepts such a block whatever the
    // proof. Other rules (collateral) may still refuse this fixture; the proof must not be why.
    LeiosKeyRegistrationRule.install(ONLY_GOOD);
    try {
      validator().applyBlockTransaction(blockTx(BAD_POP, false), 100);
    } catch (ValidationException other) {
      assertFalse(
          other.getMessage().contains("BlsKeyPossessionProofInvalidPOOL"), other.getMessage());
    }
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static LedgerValidator validator() {
    return new LedgerValidator(utxo());
  }

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(INPUT_TX, 0),
        new UtxoEntry(1_170_000, Credential.keyHash(POOL_ID), MultiAsset.EMPTY));
    return utxo;
  }

  /** {@code {0: inputs, 1: outputs, 2: fee, 4: [[19, pool, bls_pubkey, pop]]}}. */
  private static byte[] body(byte[] pop) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_TX)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeUInt(170_000)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(19)
        .writeBytes(POOL_ID)
        .writeBytes(BLS_PUBKEY)
        .writeBytes(pop)
        .toByteArray();
  }

  private static byte[] rawWits(byte[] pop) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(VKEY)
        .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(body(pop))))
        .toByteArray();
  }

  private static Transaction tx(byte[] pop) {
    return ConwayTx.decodeBody(body(pop));
  }

  private static WitnessSet wits(byte[] pop) {
    return ConwayTx.decodeWitnessSet(rawWits(pop));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(byte[] pop, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx(pop), body(pop), wits(pop), rawWits(pop), null, valid);
  }

  /** The 4-element mempool form {@code [body, wits, true, null]}. */
  private static byte[] standalone(byte[] pop) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body(pop))
        .writeEncoded(rawWits(pop))
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
