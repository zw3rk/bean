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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The <b>(+) half</b> of the Conway decoder-tightening batch (D-AUX, D-BODYREQ, D-TXOUT, and the
 * shapes D-BVEC / D-IDXRANGE observe), measured against <b>real on-chain blocks</b> rather than
 * synthetic vectors.
 *
 * <p>Every tightening in that batch is on the every-block follow path, where a decoder stricter
 * than the chain false-rejects a canonical block and wedges the follower — the #156 class. The
 * synthetic (−) vectors live beside each rule in {@code ledger-conway}; this class is the
 * counterweight: the blocks below are genuine Preview and magic-164 history, vendored into the
 * repository, and every one of them must keep decoding <b>byte-identically</b>.
 *
 * <p>The three cross-segment invariants and the two rules are asserted <em>as properties of real
 * history</em>, not just as "it did not throw": on settled chain data {@code b == w} holds, every
 * {@code auxiliary_data_set} and {@code invalid_transactions} index is in {@code [0, b)}, and every
 * transaction's declared {@code auxiliary_data_hash} matches the auxiliary data it carries. A
 * tightening that fires on any of these would be wrong, and this pins that it does not.
 */
final class Regression_conway_decoder_tightenings_accept_real_blocks {

  private static byte[] bytes(String path) throws IOException {
    try (InputStream in =
        Regression_conway_decoder_tightenings_accept_real_blocks.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: " + path);
      }
      return in.readAllBytes();
    }
  }

  private static SegwitBlock segwit(String name) throws IOException {
    return SegwitBlock.decode(bytes("/block/" + name));
  }

  /**
   * Decode one real segregated body and assert every raw component survives verbatim. {@code
   * preConway} widens the value domain for the pre-Conway eras (0-quantity assets and the {@code
   * update} field), exactly as the production multi-era fold selects it.
   */
  private static ConwayBlockBody decodeAndCheckRoundTrip(SegwitBlock block, boolean preConway) {
    List<byte[]> segments = block.segments();
    List<byte[]> rawBodies = ConwayTx.rawItems(segments.get(0));
    List<byte[]> rawWitnesses = ConwayTx.rawItems(segments.get(1));

    ConwayBlockBody body =
        assertDoesNotThrow(
            () -> ConwayBlockBody.decode(segments, preConway),
            "a real canonical block must keep decoding");
    assertEquals(rawBodies.size(), body.transactions().size());

    for (int i = 0; i < rawBodies.size(); i++) {
      ConwayBlockBody.BlockTransaction tx = body.transactions().get(i);
      assertTrue(tx.decoded(), "transaction " + i + " must decode, not be contained");
      assertArrayEquals(rawBodies.get(i), tx.bodyBytes(), "body " + i + " must survive verbatim");
      assertArrayEquals(
          rawWitnesses.get(i), tx.witnessBytes(), "witness set " + i + " must survive verbatim");
    }
    return body;
  }

  /** D-BVEC's first invariant, read off real history: the two vectors are equal in length. */
  private static void assertVectorsAgree(SegwitBlock block) {
    List<byte[]> segments = block.segments();
    int b = ConwayTx.rawItems(segments.get(0)).size();
    int w = ConwayTx.rawItems(segments.get(1)).size();
    assertEquals(b, w, "settled history never has b != w");

    Map<Integer, byte[]> aux = ConwayTx.decodeAuxiliaryDataSet(segments.get(2));
    for (int index : aux.keySet()) {
      assertTrue(index >= 0 && index < b, "aux index " + index + " must be in [0," + b + ")");
    }
    if (segments.size() > 3) {
      Set<Integer> invalid = ConwayTx.decodeInvalidTransactions(segments.get(3));
      for (int index : invalid) {
        assertTrue(
            index >= 0 && index < b, "invalid index " + index + " must be in [0," + b + ")");
      }
    }
  }

  /** D-AUX read off real history: the declared hash and the carried data agree, for every tx. */
  private static void assertAuxiliaryDataBindingHolds(ConwayBlockBody body) {
    for (ConwayBlockBody.BlockTransaction tx : body.transactions()) {
      byte[] declared = ConwayTx.auxDataHash(tx.bodyBytes());
      if (tx.auxBytes() == null) {
        assertEquals(null, declared, "no auxiliary data on chain implies no declared hash");
      } else {
        assertArrayEquals(
            Blake2b.hash256(tx.auxBytes()),
            declared,
            "a canonical block's auxiliary_data_hash always matches its auxiliary data");
        assertDoesNotThrow(() -> ConwayTx.requireValidMetadata(tx.auxBytes()));
      }
    }
  }

  // ───────────────────────── real Preview segregated blocks ─────────────────────────

  /** A real Preview Conway block with transactions — the shape mainnet runs today. */
  @Test
  void aRealPreviewConwayBlockWithTransactionsStillDecodes() throws IOException {
    SegwitBlock block = segwit("preview-conway-block-txs.cbor");
    assertEquals(7, block.blockArm(), "Conway block (blockArm 7)");
    assertVectorsAgree(block);
    ConwayBlockBody body = decodeAndCheckRoundTrip(block, false);
    assertTrue(body.transactions().size() > 0, "the fixture must carry transactions to be evidence");
    assertAuxiliaryDataBindingHolds(body);
  }

  /** A real Preview Alonzo block with transactions, through the pre-Conway value domain. */
  @Test
  void aRealPreviewAlonzoBlockWithTransactionsStillDecodes() throws IOException {
    SegwitBlock block = segwit("preview-alonzo-block-txs.cbor");
    assertEquals(5, block.blockArm(), "Alonzo block (blockArm 5)");
    assertVectorsAgree(block);
    ConwayBlockBody body = decodeAndCheckRoundTrip(block, true);
    assertTrue(body.transactions().size() > 0);
    assertAuxiliaryDataBindingHolds(body);
  }

  /**
   * A real Preview Babbage block carrying a <b>phase-2-invalid</b> transaction — the one real
   * fixture whose {@code invalid_transactions} segment is non-empty, so it is the real-chain
   * witness that D-IDXRANGE's range check accepts a genuine index.
   */
  @Test
  void aRealPreviewBabbageBlockWithAnInvalidTransactionStillDecodes() throws IOException {
    SegwitBlock block = segwit("preview-babbage-block-invalid.cbor");
    assertEquals(6, block.blockArm(), "Babbage block (blockArm 6)");
    assertEquals(
        Set.of(0),
        ConwayTx.decodeInvalidTransactions(block.segments().get(3)),
        "the fixture must really declare an invalid index, else it is not evidence");
    assertVectorsAgree(block);
    ConwayBlockBody body = decodeAndCheckRoundTrip(block, true);
    assertEquals(false, body.transactions().get(0).valid(), "index 0 is the phase-2-invalid tx");
    assertAuxiliaryDataBindingHolds(body);
  }

  /** An empty real Conway block — the boundary case the vector invariants must also accept. */
  @Test
  void aRealEmptyPreviewConwayBlockStillDecodes() throws IOException {
    SegwitBlock block = segwit("preview-conway-block.cbor");
    assertVectorsAgree(block);
    decodeAndCheckRoundTrip(block, false);
  }

  // ───────────────────── real Dijkstra non-segregated bodies ─────────────────────

  /**
   * The 330-transaction magic-164 ranking block. Non-segregated, so it exercises {@code
   * decodeNonSegregated} — the site D-IDXRANGE's second half names — and, at 330 real transactions,
   * it is the broadest sample of real {@code transaction_body} and {@code transaction_output}
   * shapes in the repository.
   */
  @Test
  void theReal330TransactionDijkstraBodyStillDecodes() throws IOException {
    BlockView view = BlockView.decode(bytes("/leios/rb-67555-dijkstra-nonseg-330tx.cbor"));
    assertTrue(view.isNonSegregatedDijkstra(), "the fixture must be the non-segregated shape");
    ConwayBlockBody body =
        assertDoesNotThrow(
            () -> ConwayBlockBody.decodeNonSegregated(view.bodySegments().get(0)),
            "330 real transactions must keep decoding");
    assertEquals(330, body.transactions().size(), "the fixture is the 330-tx block");
    for (ConwayBlockBody.BlockTransaction tx : body.transactions()) {
      assertTrue(tx.decoded(), "every real transaction must decode");
      assertTrue(tx.tx().outputs().size() > 0, "every real transaction produces outputs");
      assertTrue(tx.valid(), "no index is declared invalid, so every transaction is valid");
    }
  }

  /** A real segregated Dijkstra (magic-164) ranking block: six segments, the first four ours. */
  @Test
  void aRealSegregatedDijkstraBlockStillDecodes() throws IOException {
    BlockView view = BlockView.decode(bytes("/leios/rb-81117-dijkstra.cbor"));
    assertTrue(view.isDijkstra(), "the fixture must be a Dijkstra block");
    assertDoesNotThrow(() -> ConwayBlockBody.decode(view.bodySegments()));
  }

  /** A real magic-164 Conway ranking block, fetched over block-fetch and tag-24 wrapped. */
  @Test
  void aRealMagic164ConwayBlockStillDecodes() throws IOException {
    BlockView view = BlockView.decode(bytes("/leios/blk-17246-conway.cbor"));
    assertDoesNotThrow(() -> ConwayBlockBody.decode(view.bodySegments()));
  }
}
