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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The forge side of the {@code prototype-2026w36} block-body reshaping. The {@code block_body_hash}
 * MECHANISM is unchanged, but its PREIMAGE is not, so a forge that keeps writing the w35 shape
 * commits a hash over the wrong array and every block it produces is rejected by the network — the
 * exact failure mode that orphaned every bean RB at the previous respin.
 *
 * <pre>
 *   w35  block_body  = [invalid_transactions/nil, [* transaction], leios_cert/nil, peras_cert/nil]
 *        transaction = [transaction_body, transaction_witness_set, auxiliary_data/nil]
 *   w36  block_body        = [[* block_transaction], leios_cert/nil, peras_cert/nil]
 *        block_transaction = [transaction_body, transaction_witness_set, auxiliary_data/nil, bool]
 * </pre>
 *
 * cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
 * eras/dijkstra/impl/cddl/data/dijkstra.cddl:3-9,109-113}.
 *
 * <p>Unlike the decoders — which read the arity off the wire — the forge has no wire to read: it is
 * the one writing it. It therefore takes the generation from {@link LeiosPrototype}, whose value
 * came from the network's own {@code dijkstra-genesis.json}.
 */
final class Regression_w36_forge_block_transaction_is_valid {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final int DIJKSTRA_MAJOR = 12;
  private static final byte[] NONCE = bytes(4, 32);

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  // ---- the body writers -------------------------------------------------------------------

  @Test
  void aW36BlockTransactionCarriesItsOwnValidityFlag() {
    byte[] body = cborBytes(0x10, 6);
    byte[] wits = cborBytes(0x30, 4);
    assertArrayEquals(
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeEncoded(wits)
            .writeNull()
            .writeBool(false)
            .toByteArray(),
        NonSegregatedBlockBody.blockTransaction(body, wits, null, false),
        "a phase-2-invalid transaction is marked at the transaction, not in a body-level set");
    assertEquals(
        0x84,
        NonSegregatedBlockBody.blockTransaction(body, wits, null, true)[0] & 0xFF,
        "block_transaction is a 4-element array");
  }

  @Test
  void aW36BodyHasNoInvalidTransactionsField() {
    byte[] tx =
        NonSegregatedBlockBody.blockTransaction(cborBytes(0x10, 6), cborBytes(0x30, 4), null, true);
    byte[] assembled =
        NonSegregatedBlockBody.assembleW36(List.of(tx), Optional.empty(), Optional.empty());
    assertArrayEquals(
        new CborWriter()
            .writeArrayHeader(3)
            .writeArrayHeader(1)
            .writeEncoded(tx)
            .writeNull()
            .writeNull()
            .toByteArray(),
        assembled);
  }

  /** The empty w36 body — the shape a leader with an empty mempool forges. */
  @Test
  void theEmptyW36BodyIsThreeElements() {
    assertEquals(
        "8380f6f6",
        HexFormat.of()
            .formatHex(
                NonSegregatedBlockBody.assembleW36(List.of(), Optional.empty(), Optional.empty())),
        "[[], nil, nil] — one element shorter than w35's 84f680f6f6");
  }

  @Test
  void decodeAcceptsBothGenerationsAndRefusesAnythingElse() {
    byte[] tx =
        NonSegregatedBlockBody.blockTransaction(
            cborBytes(0x10, 6), cborBytes(0x30, 4), null, false);
    NonSegregatedBlockBody w36 =
        NonSegregatedBlockBody.decode(
            NonSegregatedBlockBody.assembleW36(List.of(tx), Optional.empty(), Optional.empty()));
    assertTrue(w36.invalidTransactions().isEmpty(), "w36 has no invalid_transactions field at all");
    assertEquals(1, w36.transactions().size());

    NonSegregatedBlockBody w35 =
        NonSegregatedBlockBody.decode(
            NonSegregatedBlockBody.assemble(
                NonSegregatedBlockBody.invalidTransactionsSet(List.of(0)),
                List.of(
                    NonSegregatedBlockBody.transaction(
                        cborBytes(0x10, 6), cborBytes(0x30, 4), null)),
                Optional.empty(),
                Optional.empty()));
    assertTrue(w35.invalidTransactions().isPresent());
    assertEquals(1, w35.transactions().size());

    byte[] alien =
        new CborWriter().writeArrayHeader(2).writeNull().writeArrayHeader(0).toByteArray();
    assertThrows(IllegalArgumentException.class, () -> NonSegregatedBlockBody.decode(alien));
  }

  // ---- the forge --------------------------------------------------------------------------

  @Test
  void theW36ForgeEmitsAThreeElementBodyAndCommitsItsFlatHash(@TempDir Path dir)
      throws IOException {
    LeiosPrototype.arm(LeiosPrototype.W42);
    ForgeLoop.Forged forged =
        dijkstraLoop(dir).forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();

    BlockView view = BlockView.decode(forged.block());
    assertTrue(view.isNonSegregatedDijkstra(), "still [8, [header, block_body]]");
    byte[] rawBody = view.bodySegments().get(0);
    assertEquals("8380f6f6", HexFormat.of().formatHex(rawBody), "the w36 empty body");

    PraosHeader header = PraosHeader.decode(forged.header());
    assertArrayEquals(Blake2b.hash256(rawBody), header.blockBodyHash());
    assertEquals(rawBody.length, header.blockBodySize());
    assertArrayEquals(
        view.computedBodyHash(),
        header.blockBodyHash(),
        "the follow side recomputes the same hash over the new preimage");
  }

  /**
   * Produce ⇄ verify agreement on the thing that matters: a phase-2-invalid transaction the forge
   * marks must come back out of the follow-path decoder marked invalid.
   */
  @Test
  void aW36ForgedInvalidTransactionDecodesBackAsInvalid(@TempDir Path dir) throws IOException {
    LeiosPrototype.arm(LeiosPrototype.W42);
    RawTx good = new RawTx(txBody(0x11), witnessSet(), null, true);
    RawTx bad = new RawTx(txBody(0x22), witnessSet(), null, false);
    ForgeLoop.Forged forged =
        dijkstraLoop(dir)
            .forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1), List.of(good, bad))
            .orElseThrow();

    byte[] rawBody = BlockView.decode(forged.block()).bodySegments().get(0);
    com.zw3rk.bean.ledger.conway.ConwayBlockBody decoded =
        com.zw3rk.bean.ledger.conway.ConwayBlockBody.decodeNonSegregated(rawBody);
    assertEquals(2, decoded.transactions().size());
    assertTrue(decoded.transactions().get(0).valid(), "the valid tx stays valid");
    assertFalse(
        decoded.transactions().get(1).valid(),
        "the phase-2-invalid tx must survive the round trip; losing it spends inputs where the"
            + " network spends collateral");
  }

  /** The deployed generation is untouched: an unarmed forge still writes the w35 body. */
  @Test
  void theW35ForgeIsUnchanged(@TempDir Path dir) throws IOException {
    LeiosPrototype.arm(LeiosPrototype.NONE);
    RawTx bad = new RawTx(txBody(0x33), witnessSet(), null, false);
    ForgeLoop.Forged forged =
        dijkstraLoop(dir)
            .forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1), List.of(bad))
            .orElseThrow();

    byte[] rawBody = BlockView.decode(forged.block()).bodySegments().get(0);
    NonSegregatedBlockBody body = NonSegregatedBlockBody.decode(rawBody);
    assertTrue(
        body.invalidTransactions().isPresent(), "w35 marks invalidity in the body-level set");
    assertEquals(
        0x83,
        body.transactions().get(0)[0] & 0xFF,
        "w35 transactions stay 3-element — no trailing is_valid");
    com.zw3rk.bean.ledger.conway.ConwayBlockBody decoded =
        com.zw3rk.bean.ledger.conway.ConwayBlockBody.decodeNonSegregated(rawBody);
    assertFalse(decoded.transactions().get(0).valid());
  }

  // ---- helpers ------------------------------------------------------------------------------

  private static ForgeLoop dijkstraLoop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop loop =
        new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, DIJKSTRA_MAJOR, 0);
    loop.setLeiosHeaderMode(com.zw3rk.bean.consensus.LeiosHeaderMode.V2);
    return loop;
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static byte[] cborBytes(int b, int n) {
    return new CborWriter().writeBytes(bytes(b, n)).toByteArray();
  }

  /** A minimal decodable Conway transaction body, so the follow-path decoder can read it back. */
  private static byte[] txBody(int seed) {
    byte[] input = new byte[32];
    java.util.Arrays.fill(input, (byte) seed);
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(input)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0))
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeUInt(170_000)
        .toByteArray();
  }

  private static byte[] witnessSet() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }
}
