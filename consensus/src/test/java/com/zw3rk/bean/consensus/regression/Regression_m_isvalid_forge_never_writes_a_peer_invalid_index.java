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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.BlockBody;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>M-ISVALID</b> (2026-09-21 adversarial review, High) — the forge half.
 *
 * <p>{@code BlockForge.body} writes the block's {@code invalid_transactions} array purely from
 * {@code RawTx.valid()}, and {@code ForgeLoop} does the same for the Dijkstra/Leios non-segregated
 * body. That is correct <em>as an encoder</em>: it must be able to express a phase-2-invalid
 * transaction, and the w35/w36 round-trip suites depend on it. What was not correct is where the
 * flag came from. {@code Mempool.Tx.toRawTx()} handed the forge the {@code is_valid} bool the
 * <b>peer</b> put on the wire, because the only normalisation sat behind the default-off {@code
 * cardano.bean.script-plan.enforce} gate. A peer therefore chose which index bean wrote into
 * {@code invalid_transactions}, and every stock node rejected the resulting block.
 *
 * <p>This pins the boundary invariant the encoder relies on: <b>the mempool hands the forge a
 * {@code valid=false} input only for a locally judged script failure</b> (B1 — admission confirms
 * the submitted {@code is_valid=false} flag against the phase-2 verdict, and a mismatch is
 * refused, never packed). A decoded-but-never-admitted false claim still round-trips the peer
 * byte — decoding is a lens, not a verdict.
 *
 * <p>RED before the fix: {@link #aWireFalseSubmissionNeverReachesTheForge} sees the hostile
 * transaction admitted and {@code BlockForge.body} writes {@code invalid_transactions = [0]}.
 */
final class Regression_m_isvalid_forge_never_writes_a_peer_invalid_index {

  private static final long MAX_BYTES = 1 << 20;

  /** The empty {@code invalid_transactions} array — CBOR {@code 0x80}. */
  private static final byte[] NO_INVALID_INDICES = new byte[] {(byte) 0x80};

  private String priorGate;

  @BeforeEach
  void clearOwnerGate() {
    priorGate = System.getProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
    // The shipped default posture: the script-purpose owner gate is OFF.
    System.clearProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
  }

  @AfterEach
  void restoreOwnerGate() {
    if (priorGate == null) {
      System.clearProperty(ScriptPurposePlan.ENFORCE_PROPERTY);
    } else {
      System.setProperty(ScriptPurposePlan.ENFORCE_PROPERTY, priorGate);
    }
  }

  @Test
  void aWireFalseSubmissionNeverReachesTheForge() {
    // A perfectly ordinary, script-free transaction with a real vkey witness over its txid — the
    // one hostile byte is the envelope's third element, 0xf4. The txid is Blake2b-256 of the BODY,
    // so that byte changes neither the id nor the witness: TxSubmission2's returned-tx check passes
    // and the tx re-diffuses unchanged.
    Signed hostile = signedTransfer(false);
    assertEquals(
        (byte) 0xf4,
        hostile.standalone()[hostile.validityFlagOffset()],
        "the envelope's is_valid element is the single wire byte under the peer's control");

    Mempool mempool = Mempool.witnessesValid(MAX_BYTES);
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(hostile.standalone()),
            "admission must refuse a standalone transaction declaring is_valid=false");
    assertTrue(rejected.reason().contains("is_valid=false"), rejected.reason());

    List<RawTx> forgeInputs = mempool.bodyTxs();
    assertEquals(0, forgeInputs.size(), "the refused transaction is not a forge input");
    assertArrayEquals(
        NO_INVALID_INDICES,
        BlockForge.body(forgeInputs).invalidTransactions(),
        "with nothing held, the forged body's invalid_transactions is the empty array");
  }

  @Test
  void theEncoderStillFaithfullyWritesAnIndexItIsGiven() {
    // Why the invariant has to live at admission and at the mempool→forge boundary, and NOT in the
    // encoder: BlockForge.body writes exactly what RawTx.valid() says, and it must keep doing so (a
    // genuine phase-2-invalid transaction has to be expressible, and the Dijkstra w35/w36 bodies
    // round-trip through it). This is the body the pre-fix mempool produced for the hostile
    // submission above — one every stock node rejects, from one peer-supplied byte.
    Signed hostile = signedTransfer(false);
    Mempool.Tx decoded = Mempool.Tx.decode(hostile.standalone());
    assertTrue(!decoded.valid(), "the wire flag decodes verbatim — by design, the decoder is a lens");

    BlockBody body =
        BlockForge.body(List.of(new RawTx(hostile.body(), hostile.wits(), null, decoded.valid())));
    assertArrayEquals(
        new CborWriter().writeArrayHeader(1).writeUInt(0).toByteArray(),
        body.invalidTransactions(),
        "the encoder writes index 0 into invalid_transactions — which is exactly why only a"
            + " locally judged script failure (B1) may ever come out of the mempool carrying it");
  }

  @Test
  void aDecodedButNeverAdmittedFalseClaimIsJudgedAtTheMempoolBoundary() {
    // B1: decoding is a lens, not a verdict — it preserves the peer's is_valid=false claim
    // verbatim, and toRawTx carries it (the encoder half above proves the flag round-trips into
    // invalid_transactions=[0] when it is set). The judgement lives at the mempool boundary: a
    // witness-only mempool cannot build a ScriptContext, so it refuses the unjudged claim and
    // nothing reaches the forge.
    Mempool.Tx decoded = Mempool.Tx.decode(signedTransfer(false).standalone());
    assertTrue(!decoded.valid(), "the wire flag decodes verbatim — by design, the decoder is a lens");
    RawTx unjudged = decoded.toRawTx().orElseThrow();
    assertTrue(!unjudged.valid(), "the unjudged peer claim is carried, not laundered to valid");

    Mempool mempool = Mempool.witnessesValid(MAX_BYTES);
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(signedTransfer(false).standalone()),
            "an unjudged is_valid=false claim is refused at the boundary");
    assertTrue(rejected.reason().contains("is_valid=false"), rejected.reason());
    assertEquals(0, mempool.bodyTxs().size(), "the refused claim is not a forge input");
    assertTrue(
        Mempool.Tx.decode(signedTransfer(true).standalone()).toRawTx().isPresent(),
        "the honest transaction still packs");
  }

  @Test
  void theHonestSubmissionForgesAnEmptyInvalidTransactions() {
    // The positive: the same transaction with the honest flag is admitted and the forged Conway
    // body carries an EMPTY invalid_transactions, so a stock node's recomputed tag agrees.
    Signed honest = signedTransfer(true);

    Mempool mempool = Mempool.witnessesValid(MAX_BYTES);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(honest.standalone()));

    List<RawTx> forgeInputs = mempool.bodyTxs();
    assertEquals(1, forgeInputs.size(), "the honest transaction is packed");
    assertTrue(forgeInputs.get(0).valid(), "it reaches the forge with the local verdict: valid");

    BlockBody body = BlockForge.body(forgeInputs);
    assertArrayEquals(
        NO_INVALID_INDICES,
        body.invalidTransactions(),
        "the forged body marks no transaction phase-2 invalid");
    assertArrayEquals(
        // transaction_bodies = [body] — the body is spliced verbatim.
        new CborWriter().writeArrayHeader(1).writeEncoded(honest.body()).toByteArray(),
        body.transactionBodies(),
        "sanity: the forged transaction_bodies segment carries the submitted body");
  }

  // ---- fixtures ------------------------------------------------------------------------------

  /** A signed standalone transaction together with the parts a test needs to inspect. */
  private record Signed(byte[] body, byte[] wits, byte[] standalone, int validityFlagOffset) {}

  /**
   * A script-free one-in/one-out transfer in the Conway 4-element standalone envelope, carrying a
   * real Ed25519 witness over its txid so a witness-only mempool admits it. {@code valid} is the
   * envelope's third element — the byte a peer controls.
   */
  private static Signed signedTransfer(boolean valid) {
    byte[] body = transferBody();
    byte[] txId = Blake2b.hash256(body);
    byte[] secret = bytes(0xA0, Ed25519.SECRET_KEY_SIZE);
    byte[] wits = vkeyWitnessSet(secret, txId);
    byte[] standalone =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeEncoded(wits)
            .writeBool(valid)
            .writeNull()
            .toByteArray();
    // [0x84][body…][wits…][is_valid][0xf6] — the flag sits one byte before the trailing null.
    return new Signed(body, wits, standalone, standalone.length - 2);
  }

  /** One input, one output, a fee — no scripts, no redeemers, nothing phase-2 can touch. */
  private static byte[] transferBody() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0) // inputs = [ [tx_id(32), index] ]
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(bytes(0x40, 32))
        .writeUInt(0)
        .writeUInt(1) // outputs = [ [address(29), coin] ]
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(bytes(0x60, 29))
        .writeUInt(2_000_000)
        .writeUInt(2) // fee
        .writeUInt(180_000)
        .toByteArray();
  }

  /** A witness set {@code {0: [[vkey, signature]]}} signing {@code txId} with {@code secret}. */
  private static byte[] vkeyWitnessSet(byte[] secret, byte[] txId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(secret))
        .writeBytes(Ed25519.sign(secret, txId))
        .toByteArray();
  }

  private static byte[] bytes(int seed, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (seed + i);
    }
    return a;
  }
}
