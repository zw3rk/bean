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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.BlockBody;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (Musashi respin, prototype-2026w27/w28) — the Dijkstra RB <b>body</b> format change.
 * Per {@code lode/research/leios/respin-wire-2026-07.md}: when bean forges the 12-field (v2) Leios
 * header, the block body must be the <b>4-element NON-SEGWIT</b> array
 *
 * <pre>
 *   block_body = [ invalid_transactions/ nil, transactions: [* transaction],
 *                  leios_certificate/ nil, peras_certificate/ nil ]
 *   transaction = [transaction_body, transaction_witness_set, auxiliary_data/ nil]
 * </pre>
 *
 * with {@code block_body_hash = Blake2b256(raw block_body bytes)} (the MemoBytes hash) — NOT the
 * Conway segwit merkle-triple — and the block wrapper {@code [8, [header, block_body]]} (the shape
 * bean's own follow path already decodes: {@link BlockView#isNonSegregatedDijkstra()}). A bean
 * forging the pre-respin 6-segment segwit body emits blocks w27+ peers cannot decode — the root
 * cause of every bean RB orphaning on the respun net.
 *
 * <p>Pins: (a) the forged body round-trips byte-exact through bean's own new-shape decoders
 * ({@link BlockView} + {@link NonSegregatedBlockBody}); (b) the header's {@code block_body_hash} is
 * the flat {@code Blake2b256(raw body bytes)}; (c) a 10-field-header (v1) forge still emits the OLD
 * segwit body byte-identically — the deployed default is unchanged until the detector flips.
 */
final class Regression_respin_rb_nonsegwit_body {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final int DIJKSTRA_MAJOR = 12; // Era.DIJKSTRA — the arm-8 forge path
  private static final byte[] NONCE = bytes(4, 32);

  // ---- (a)+(b) v2 header ⇒ 4-element non-segwit body, flat body hash --------------------------

  @Test
  void v2ForgeEmitsTheEmptyNonSegwitBodyWithFlatBodyHash(@TempDir Path dir) throws IOException {
    ForgeLoop.Forged forged = leadAndForge(dijkstraLoop(dir, /* v2= */ true));

    // The wire block is [8, [header, block_body]] — exactly ONE body element after the header,
    // the shape BlockView classifies as the respin non-segregated Dijkstra body.
    BlockView view = BlockView.decode(forged.block());
    assertTrue(view.isDijkstra(), "arm-8 Dijkstra block");
    assertTrue(
        view.isNonSegregatedDijkstra(),
        "v2 (12-field header) forge must emit the non-segregated body: [8, [header, block_body]]");
    byte[] rawBody = view.bodySegments().get(0);

    // Empty mempool ⇒ the critical empty-body case: [nil, [], nil, nil] = 84 f6 80 f6 f6.
    assertEquals("84f680f6f6", HexFormat.of().formatHex(rawBody), "empty body is [nil,[],nil,nil]");

    // (b) block_body_hash = Blake2b256(raw body bytes) — the flat MemoBytes hash.
    PraosHeader header = PraosHeader.decode(forged.header());
    assertArrayEquals(
        Blake2b.hash256(rawBody),
        header.blockBodyHash(),
        "block_body_hash is the flat Blake2b256 over the raw body bytes");
    assertArrayEquals(view.computedBodyHash(), header.blockBodyHash(), "follow-side hash agrees");
    assertEquals(rawBody.length, header.blockBodySize(), "block_body_size = raw body byte length");

    // (a) round-trip through bean's own new-shape decoder, byte-exact re-assembly.
    NonSegregatedBlockBody decoded = NonSegregatedBlockBody.decode(rawBody);
    assertTrue(decoded.invalidTransactions().isEmpty(), "no invalid txs ⇒ nil");
    assertTrue(decoded.transactions().isEmpty(), "empty tx list");
    assertTrue(decoded.leiosCertificate().isEmpty(), "no cert ⇒ nil");
    assertTrue(decoded.perasCertificate().isEmpty(), "no peras cert ⇒ nil");
    assertArrayEquals(
        rawBody,
        NonSegregatedBlockBody.assemble(
            decoded.invalidTransactions(),
            decoded.transactions(),
            decoded.leiosCertificate(),
            decoded.perasCertificate()),
        "the body round-trips byte-exact through decode → assemble");
  }

  @Test
  void v2ForgeCarriesWholeTxsPreservingTheOriginalBytes(@TempDir Path dir) throws IOException {
    // Two mempool txs — one with auxiliary data, one without. The mempool holds full Conway tx
    // parts; the respin body re-frames each as [body, wits, aux/nil] (no is_valid element) while
    // preserving the part bytes EXACTLY.
    RawTx withAux = new RawTx(cborBytes(0x10, 20), cborBytes(0x30, 12), cborBytes(0x50, 7), true);
    RawTx noAux = new RawTx(cborBytes(0x60, 25), cborBytes(0x70, 9), null, true);
    ForgeLoop.Forged forged =
        dijkstraLoop(dir, /* v2= */ true)
            .forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1), List.of(withAux, noAux))
            .orElseThrow();

    BlockView view = BlockView.decode(forged.block());
    assertTrue(view.isNonSegregatedDijkstra());
    byte[] rawBody = view.bodySegments().get(0);
    NonSegregatedBlockBody decoded = NonSegregatedBlockBody.decode(rawBody);
    assertEquals(2, decoded.transactions().size(), "both txs carried whole");
    assertArrayEquals(
        NonSegregatedBlockBody.transaction(
            withAux.body(), withAux.witnessSet(), withAux.auxiliaryData()),
        decoded.transactions().get(0),
        "tx 0 is [body, wits, aux] with the original bytes spliced verbatim");
    assertArrayEquals(
        NonSegregatedBlockBody.transaction(noAux.body(), noAux.witnessSet(), null),
        decoded.transactions().get(1),
        "tx 1 is [body, wits, nil] with the original bytes spliced verbatim");
    // The 3-element transaction shape drops is_valid: [body, wits, aux/nil].
    assertEquals(0x83, decoded.transactions().get(0)[0] & 0xFF, "transaction is a 3-element array");
    // Hash + size still bind the raw body bytes.
    PraosHeader header = PraosHeader.decode(forged.header());
    assertArrayEquals(Blake2b.hash256(rawBody), header.blockBodyHash());
    assertEquals(rawBody.length, header.blockBodySize());
    assertEquals(2, forged.txCount());
  }

  // ---- (c) v1 (10-field header) still forges the OLD segwit body byte-identically -------------

  @Test
  void v1ForgeStillEmitsTheLegacySegwitBodyByteIdentically(@TempDir Path dir) throws IOException {
    RawTx tx = new RawTx(cborBytes(0x10, 20), cborBytes(0x30, 12), cborBytes(0x50, 7), true);
    ForgeLoop.Forged forged =
        dijkstraLoop(dir, /* v2= */ false)
            .forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1), List.of(tx))
            .orElseThrow();

    // Still the 6-segment segwit ranking block, valid merkle body hash — NOT non-segregated.
    BlockView view = BlockView.decode(forged.block());
    assertTrue(view.isDijkstra());
    assertFalse(view.isNonSegregatedDijkstra(), "v1 keeps the deployed 6-segment segwit body");
    DijkstraBlock decoded = DijkstraBlock.decode(forged.block());
    assertTrue(decoded.bodyHashValid(), "segwit merkle body hash still binds");

    // Byte-identical to the pre-respin assembly: header + the four Conway segments + nil certs.
    BlockBody body = BlockForge.body(List.of(tx));
    assertArrayEquals(
        DijkstraBlock.encode(
            forged.header(),
            body.transactionBodies(),
            body.transactionWitnessSets(),
            body.auxiliaryDataSet(),
            body.invalidTransactions(),
            DijkstraBlock.absentLeiosCertSegment(),
            DijkstraBlock.absentPerasCertSegment()),
        forged.block(),
        "the 10-field-header forge is byte-identical to the deployed segwit assembly");

    // And the header commits to the segwit merkle hash over the six segments.
    PraosHeader header = PraosHeader.decode(forged.header());
    assertArrayEquals(
        DijkstraBlock.bodyHash(
            List.of(
                body.transactionBodies(),
                body.transactionWitnessSets(),
                body.auxiliaryDataSet(),
                body.invalidTransactions(),
                DijkstraBlock.absentLeiosCertSegment(),
                DijkstraBlock.absentPerasCertSegment())),
        header.blockBodyHash());
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static ForgeLoop dijkstraLoop(Path dir, boolean v2) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop loop =
        new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, DIJKSTRA_MAJOR, 0);
    loop.setLeiosHeaderMode(
        v2
            ? com.zw3rk.bean.consensus.LeiosHeaderMode.V2
            : com.zw3rk.bean.consensus.LeiosHeaderMode.V1);
    return loop;
  }

  private static ForgeLoop.Forged leadAndForge(ForgeLoop loop) {
    return loop.forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /**
   * A valid single CBOR item (a definite byte string over {@link #bytes}) — tx body/witness/aux
   * parts must be well-formed CBOR items or the segment/raw-item decoders cannot re-slice them.
   */
  private static byte[] cborBytes(int b, int n) {
    return new com.zw3rk.bean.cbor.CborWriter().writeBytes(bytes(b, n)).toByteArray();
  }
}
