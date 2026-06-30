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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for #120 — the epoch-34 self-forge of the magic-164 pool registrations.
 *
 * <p>The magic-164 Leios upstream relay forward-translates bean's diffused <em>value</em> txs but
 * never its diffused <em>cert</em> txs, so the pool registrations must be SELF-FORGED: bean (JAVA1)
 * forges its own arm-8 Dijkstra ranking blocks carrying the registration certs. A pool-registration
 * tx is submitted to bean over N2C by the vendored Conway {@code cardano-cli build-raw}, which
 * emits the Conway 4-element standalone form {@code [body, witness_set, is_valid,
 * auxiliary_data/null]}. The Dijkstra era dropped that top-level {@code is_valid} bool (it moved to
 * the block-level {@code invalid_transactions}), so a native Dijkstra tx is the 3-element {@code
 * [body, witness_set, auxiliary_data/null]}.
 *
 * <p>This pins that the FORGE path emits the cert tx in the native Dijkstra shape: a Cardano block
 * body is <b>segregated-witness</b> (parallel {@code transaction_bodies} / {@code
 * transaction_witness_sets} arrays with the validity flag living only in the block-level {@code
 * invalid_transactions}), so {@link com.zw3rk.bean.consensus.BlockForge#body} splices each
 * tx's decoded body and witness set <em>separately</em> — the standalone {@code is_valid} envelope
 * byte is never carried into a body segment. A naive forge that spliced the verbatim 4-element
 * standalone bytes into the {@code transaction_bodies} segment would emit a malformed Dijkstra
 * block (a 4-element array where a {@code transaction_body} map is expected); the body-segment
 * assertion below would catch that.
 */
final class Regression_120_forge_cert_tx_native_dijkstra {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview
  private static final long MAX_BYTES = 1_000_000;

  /** A reproducible byte pattern (distinct per seed) for keys, hashes and addresses. */
  private static byte[] bytes(int seed, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (seed + i);
    }
    return a;
  }

  /** A fresh forge loop over an empty ChainDB at the given protocol major (selects the era). */
  private static ForgeLoop freshLoop(Path dir, int protocolMajor) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(
        chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, protocolMajor, 0);
  }

  /**
   * A pool-registration-style transaction body: one input, one output, a fee, and a (stake
   * registration) certificate at key 4 — so it is a genuine "cert tx", the class the upstream relay
   * never forge-translates.
   */
  private static byte[] certTxBody() {
    return new CborWriter()
        .writeMapHeader(4)
        // key 0: inputs = [ [tx_id(32), index] ]
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(bytes(0x40, 32))
        .writeUInt(0)
        // key 1: outputs = [ [address, coin] ] (legacy 2-element output)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(bytes(0x60, 29)) // enterprise testnet address (header 0x60 + 28-byte key hash)
        .writeUInt(2_000_000)
        // key 2: fee
        .writeUInt(2)
        .writeUInt(180_000)
        // key 4: certificates = [ [0, [0, key_hash(28)]] ]  (stake_registration)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0) // stake_registration tag
        .writeArrayHeader(2)
        .writeUInt(0) // key credential
        .writeBytes(bytes(0x80, 28))
        .toByteArray();
  }

  /** A witness set {@code {0: [[vkey, signature]]}} signing {@code txId} with {@code secret}. */
  private static byte[] vkeyWitnessSet(byte[] secret, byte[] txId) {
    byte[] vkey = Ed25519.derivePublicKey(secret);
    byte[] signature = Ed25519.sign(secret, txId);
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(signature)
        .toByteArray();
  }

  /**
   * The seven body segments of an arm-8 Dijkstra ranking block: {@code [8, [header, seg0..seg5]]}.
   */
  private static List<byte[]> dijkstraSegments(byte[] cardanoBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(cardanoBlock));
    r.readArrayHeader(); // [arm, block]
    r.readUInt(); // arm 8
    long n = r.readArrayHeader(); // [header, seg0..seg5]
    byte[][] segs = new byte[(int) n][];
    for (int i = 0; i < n; i++) {
      segs[i] = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    }
    return List.of(segs);
  }

  @Test
  void forgesAConwaySubmittedCertTxAsNativeDijkstra(@TempDir Path dir) throws IOException {
    // 1. A pool-registration cert tx submitted to bean in the Conway 4-element standalone form,
    // with
    //    a real vkey witness over its txid — exactly what the vendored Conway cli build-raw emits.
    byte[] body = certTxBody();
    byte[] txId = Blake2b.hash256(body); // tx id = Blake2b-256 of the transaction_body
    byte[] signerSecret = bytes(0xA0, Ed25519.SECRET_KEY_SIZE);
    byte[] wits = vkeyWitnessSet(signerSecret, txId);
    byte[] conwayCertTx =
        new CborWriter()
            .writeArrayHeader(4) // Conway: [body, witness_set, is_valid, auxiliary_data/null]
            .writeEncoded(body)
            .writeEncoded(wits)
            .writeBool(true)
            .writeNull()
            .toByteArray();
    assertEquals((byte) 0x84, conwayCertTx[0], "submitted in the Conway 4-element form");

    // 2. Admit it to a relaxed (witness-only, no ledger loaded) mempool — the magic-164
    // from-genesis
    //    node's phase-1 floor. A valid witness over the txid is accepted.
    Mempool mempool = Mempool.witnessesValid(MAX_BYTES);
    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(conwayCertTx),
        "the Conway cert tx is admitted (its vkey witness validates over the txid)");
    List<RawTx> bodyTxs = mempool.bodyTxs();
    assertEquals(1, bodyTxs.size(), "the cert tx is held for forging");

    // 3. Self-forge an arm-8 Dijkstra ranking block carrying it (JAVA1 at the Dijkstra major).
    ForgeLoop loop = freshLoop(dir, Era.DIJKSTRA.protocolMajorLow());
    Ratio one = Ratio.of(1, 1); // f = sigma = 1 leads every slot
    ForgeLoop.Forged forged = loop.forgeSlot(34_000, bytes(4, 32), one, one, bodyTxs).orElseThrow();
    byte[] cardanoBlock = forged.block();
    assertEquals(Era.DIJKSTRA.blockArm(), arm(cardanoBlock), "an arm-8 Dijkstra cardanoBlock");

    // 4. The forged block carries the cert tx in the NATIVE Dijkstra (segregated) shape: the body
    //    segment holds the bare transaction_body — NOT the 4-element standalone wrapper — and the
    //    is_valid bool is gone (no entry in invalid_transactions for a valid tx).
    DijkstraBlock rb = DijkstraBlock.decode(cardanoBlock);
    assertEquals(1, rb.transactionCount(), "the Dijkstra block carries the one cert tx");
    assertArrayEquals(
        body,
        rb.transactionBodies().get(0),
        "the transaction_body is spliced verbatim — the 4-element is_valid envelope is stripped");
    assertEquals(
        5,
        new CborReader(MemorySegment.ofArray(rb.transactionBodies().get(0))).peekMajorType(),
        "the body segment entry is a transaction_body map, not a 4-element standalone array");
    assertTrue(rb.bodyHashValid(), "the forged Dijkstra block's body hash binds to its header");

    List<byte[]> segs = dijkstraSegments(cardanoBlock);
    byte[] forgedWits = ConwayTx.rawItems(segs.get(2)).get(0); // segs: [header, body, wits, ...]
    assertArrayEquals(wits, forgedWits, "the witness set is carried in the parallel segment");
    assertTrue(
        ConwayTx.rawItems(segs.get(4)).isEmpty(), // invalid_transactions segment is empty
        "a valid tx leaves invalid_transactions empty (the is_valid flag did not leak into it)");

    // 5. Reconstruct the standalone tx the block now represents and prove it is a native 3-element
    //    Dijkstra tx that SELF-VALIDATES through the same phase-1 witness validator: same txid
    // (body
    //    untouched), witnesses still bind, and a fresh relaxed mempool re-admits it.
    byte[] dijkstraTx =
        new CborWriter()
            .writeArrayHeader(3) // Dijkstra: [body, witness_set, auxiliary_data/null]
            .writeEncoded(rb.transactionBodies().get(0))
            .writeEncoded(forgedWits)
            .writeNull()
            .toByteArray();
    assertEquals((byte) 0x83, dijkstraTx[0], "re-served as the native Dijkstra 3-element form");

    Mempool.Tx reDecoded = Mempool.Tx.decode(dijkstraTx);
    assertTrue(reDecoded.valid(), "a 3-element Dijkstra tx defaults to valid (no top-level flag)");
    assertArrayEquals(
        txId, reDecoded.transaction().txId(), "the txid is preserved (the body is untouched)");
    Mempool reMempool = Mempool.witnessesValid(MAX_BYTES);
    assertInstanceOf(
        Mempool.Accepted.class,
        reMempool.admit(dijkstraTx),
        "the native Dijkstra-shaped cert tx self-validates (witnesses still bind to the body)");
  }

  /** The era-union arm of a {@code cardanoBlock} ({@code [arm, era_block]}). */
  private static int arm(byte[] cardanoBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(cardanoBlock));
    r.readArrayHeader();
    return (int) r.readUInt();
  }
}
