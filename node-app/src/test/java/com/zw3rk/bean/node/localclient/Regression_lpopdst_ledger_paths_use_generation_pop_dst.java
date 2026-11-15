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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.BlsVote.PopDst;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DijkstraCertificateSlots;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.node.leios.LeiosPopVerifier;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L-POPDST — which domain-separation tag the ledger paths VERIFY a tag-19 proof of possession
 * under. Gate B bound the two-argument {@code BlsVote.verifyPossessionProof}, whose tag comes from
 * {@code -Dcardano.bean.leios.pop.dst} and defaults to the pre-#695 SIGNING tag, while the W36
 * committee ({@code LeiosSeatCommittee}) resolves it by generation ({@code LeiosPopDst}: W35 →
 * SIGNING_SUITE, W36 → POP_SUITE). On the W36 chain every valid registration was judged invalid.
 *
 * <p>Authoritative tag: cardano-base {@code fbfb3f05d8092492f000264edca2d7a1a105741a} (the {@code
 * leios-prototype} merge of {@code perturbing/fix-bls-pop-dst}), {@code
 * cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs:255-259} {@code popDST}: for
 * the min-signature variant (keys in G2, proofs in G1 — Leios' 96-byte key, 48-byte proof) {@code
 * "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_"}, used by {@code createPossessionProofDSIGN} /
 * {@code verifyPossessionProofDSIGN} ({@code :577-586}). The pre-#695 pin ({@code 9c6078d9}, {@code
 * Internal.hs:129-130} {@code minSigPoPDST}) used {@code "BLS_SIG_..."}.
 *
 * <p>Every site binds {@link LeiosPopVerifier}: Gate B ({@link LedgerHandleTxApplier}) directly,
 * and mempool / block apply through {@link LeiosPopVerifier#installProcessWide()}, which {@code
 * FullNodeMain} calls at boot. Each is exercised below with real BLS proofs made under each tag.
 */
final class Regression_lpopdst_ledger_paths_use_generation_pop_dst {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);
  private static final byte[] POOL_ID = Blake2b.hash224(VKEY);
  private static final byte[] INPUT_TX = filled(32, 0xAB);
  private static final BigInteger BLS_SK = BlsVote.secretKeyFromIetfKeygen(filled(32, 0x19));
  private static final byte[] BLS_PK = BlsVote.publicKey(BLS_SK);

  @BeforeEach
  void noOperatorOverride() {
    assumeTrue(
        System.getProperty(BlsVote.POP_DST_PROPERTY) == null,
        "the generation must decide; an operator override would mask it");
  }

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
    LeiosKeyRegistrationRule.resetForTesting();
    DijkstraCertificateSlots.resetForTesting();
  }

  @Test
  void theTagsAreCardanoBasesSpellings() {
    assertArrayEquals(
        "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_".getBytes(StandardCharsets.US_ASCII),
        PopDst.POP_SUITE.tag());
    assertArrayEquals(
        "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_".getBytes(StandardCharsets.US_ASCII),
        PopDst.SIGNING_SUITE.tag());
  }

  // ---- Gate B (LedgerHandleTxApplier) -----------------------------------------------------------

  @Test
  void gateBW42AcceptsAPopSuiteProof(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    assertDoesNotThrow(() -> gateB(dir, PopDst.POP_SUITE));
  }

  @Test
  void gateBW42RejectsASigningSuiteProof(@TempDir Path dir) {
    LeiosPrototype.arm(LeiosPrototype.W42);
    ValidationException e =
        assertThrows(ValidationException.class, () -> gateB(dir, PopDst.SIGNING_SUITE));
    assertTrue(e.getMessage().contains("BlsKeyPossessionProofInvalidPOOL"), e.getMessage());
  }

  @Test
  void gateBW35AcceptsASigningSuiteProof(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.NONE);
    assertDoesNotThrow(() -> gateB(dir, PopDst.SIGNING_SUITE));
  }

  @Test
  void gateBW35RejectsAPopSuiteProof(@TempDir Path dir) {
    LeiosPrototype.arm(LeiosPrototype.NONE);
    ValidationException e =
        assertThrows(ValidationException.class, () -> gateB(dir, PopDst.POP_SUITE));
    assertTrue(e.getMessage().contains("BlsKeyPossessionProofInvalidPOOL"), e.getMessage());
  }

  // ---- mempool / block apply (the process-wide verifier) ----------------------------------------

  @Test
  void installedVerifierW42AcceptsPopSuiteAndRejectsSigningSuite() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LeiosPopVerifier.installProcessWide();
    assertInstanceOf(Mempool.Accepted.class, mempoolAdmit(PopDst.POP_SUITE));
    Mempool.Rejected r =
        assertInstanceOf(Mempool.Rejected.class, mempoolAdmit(PopDst.SIGNING_SUITE));
    assertTrue(r.reason().contains("BlsKeyPossessionProofInvalidPOOL"), r.reason());
  }

  @Test
  void installedVerifierW35AcceptsSigningSuiteAndRejectsPopSuite() {
    LeiosPrototype.arm(LeiosPrototype.NONE);
    LeiosPopVerifier.installProcessWide();
    assertInstanceOf(Mempool.Accepted.class, mempoolAdmit(PopDst.SIGNING_SUITE));
    Mempool.Rejected r = assertInstanceOf(Mempool.Rejected.class, mempoolAdmit(PopDst.POP_SUITE));
    assertTrue(r.reason().contains("BlsKeyPossessionProofInvalidPOOL"), r.reason());
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static void gateB(Path dir, PopDst dst) throws Exception {
    byte[] body = body(BlsVote.possessionProof(BLS_SK, dst));
    byte[] envelope =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(body)
            .writeEncoded(wits(body))
            .writeNull()
            .toByteArray();
    // W42: the gate reads 4-element block transactions; below W42 it reads the 3-element
    // mempool envelope.
    byte[] tx =
        LeiosPrototype.active().atLeast(LeiosPrototype.W42)
            ? TxEnvelope.blockInclusionOf(envelope)
            : envelope;
    try (LsmUtxoStore s = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY)) {
      s.put(INPUT_TX, 0, txOut(enterprise(POOL_ID), 1_170_000), 5);
      s.flush(5);
      new LedgerHandleTxApplier(100).apply(LedgerHandle.base(s), tx);
    }
  }

  private static Mempool.Result mempoolAdmit(PopDst dst) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(INPUT_TX, 0),
        new UtxoEntry(1_170_000, Credential.keyHash(POOL_ID), MultiAsset.EMPTY));
    byte[] body = body(BlsVote.possessionProof(BLS_SK, dst));
    byte[] standalone =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeEncoded(wits(body))
            .writeBool(true)
            .writeNull()
            .toByteArray();
    // At protocol major 12: below decoder version 12 a tag-19 certificate does not decode (X23),
    // so the mempool reads one, and runs its rule, only at a Dijkstra tip.
    Mempool mempool = new Mempool(utxo, null, -1, 1 << 20);
    mempool.setProtocolMajor(12);
    return mempool.admit(standalone, true);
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
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11))
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeUInt(170_000)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(19)
        .writeBytes(POOL_ID)
        .writeBytes(BLS_PK)
        .writeBytes(pop)
        .toByteArray();
  }

  private static byte[] wits(byte[] body) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(VKEY)
        .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(body)))
        .toByteArray();
  }

  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] enterprise(byte[] keyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(keyHash, 0, addr, 1, 28);
    return addr;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
