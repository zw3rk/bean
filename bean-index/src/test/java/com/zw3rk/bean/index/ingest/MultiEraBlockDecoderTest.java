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
package com.zw3rk.bean.index.ingest;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The all-era ingest decode ({@link MultiEraBlockDecoder}) on <b>real</b> on-chain blocks: a Byron
 * main block (arm 1), a multi-tx Byron block, and an Alonzo segwit block (arm 5) — proving
 * bean-index can project pre-Conway eras into its {@link BlockTransaction} model, the from-genesis
 * foundation. Byron is ada-only (no assets/datums/scripts); the segwit eras decode via the {@code
 * preConway} value domain. Fixtures are real chain blocks vendored from {@code ledger-byron}/{@code
 * node-app}.
 */
final class MultiEraBlockDecoderTest {

  @Test
  void skipsByronEbbBoundaryBlocks() {
    // Regression: the mainnet from-genesis fold hit a non-monotonic apply at slot 43200 — a Byron
    // EBB (cardanoBlock arm 0) had been decoded as an empty-tx block and applied, colliding on slot
    // with the first regular block of the epoch. arm 0 must be SKIPPED (it carries no txs). Mainnet
    // has a Byron EBB per epoch; preprod's minimal Byron never exercised this.
    byte[] ebb = new byte[] {(byte) 0x82, 0x00, (byte) 0x80}; // CBOR [0, []] — cardanoBlock arm 0
    assertTrue(
        MultiEraBlockDecoder.transactions(ebb).isEmpty(),
        "a Byron EBB (arm 0) is skipped, not folded as an empty block");
  }

  private static byte[] fixture(String name) throws IOException {
    try (InputStream in = MultiEraBlockDecoderTest.class.getResourceAsStream("/blocks/" + name)) {
      return in.readAllBytes();
    }
  }

  @Test
  void decodesByronMainBlock() throws IOException {
    List<BlockTransaction> txs =
        MultiEraBlockDecoder.transactions(fixture("mainnet-byron-block-1tx.cbor")).orElseThrow();
    assertEquals(1, txs.size(), "the 1-tx Byron main block");
    BlockTransaction btx = txs.get(0);
    assertTrue(btx.valid(), "Byron has no phase-2 — every tx is valid");
    assertEquals(32, btx.tx().txId().length, "Byron TxId = Blake2b256(verbatim tx)");
    assertFalse(btx.tx().inputs().isEmpty(), "Byron tx spends inputs");
    assertFalse(btx.tx().outputs().isEmpty(), "Byron tx produces outputs");
    Transaction.Output o = btx.tx().outputs().get(0);
    assertTrue(o.address().length > 0, "Byron output carries a bootstrap address");
    assertTrue(o.value().coin() > 0, "Byron output carries lovelace");
    assertTrue(
        o.value().multiAsset().quantities().isEmpty(), "Byron is ada-only — no native assets");
  }

  @Test
  void decodesByronMultiTxBlock() throws IOException {
    List<BlockTransaction> txs =
        MultiEraBlockDecoder.transactions(fixture("mainnet-byron-block-multitx.cbor"))
            .orElseThrow();
    assertEquals(3, txs.size(), "the multi-tx Byron block (3 txs)");
    txs.forEach(btx -> assertFalse(btx.tx().outputs().isEmpty()));
  }

  @Test
  void projectsAByronOutputIntoAQueryableMatch() throws IOException {
    // End-to-end: decode a Byron block, fold it into the index, and resolve the output by its
    // bootstrap address — the from-genesis projection (pre-Conway eras become queryable Matches).
    List<BlockTransaction> txs =
        MultiEraBlockDecoder.transactions(fixture("mainnet-byron-block-1tx.cbor")).orElseThrow();
    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(new IngestBlock(new IndexPoint(1000, new byte[32]), 1, txs));
    byte[] address = txs.get(0).tx().outputs().get(0).address();
    assertEquals(
        1,
        idx.matchesByAddress(address).size(),
        "the Byron output is queryable by its bootstrap address");
  }

  @Test
  void skipsMalformedMinimalDijkstraBlockCleanly() {
    // A malformed/minimal Dijkstra arm must skip cleanly instead of crashing the from-genesis fold.
    // Valid staged Dijkstra ranking blocks are covered by allErasAcceptsValidDijkstraRankingBlock.
    byte[] dijkstraBlock = new byte[] {(byte) 0x82, 0x08, (byte) 0x80}; // [8, []]
    assertTrue(
        MultiEraBlockDecoder.transactions(dijkstraBlock).isEmpty(),
        "a malformed Dijkstra (arm 8) block is skipped, not decoded");
  }

  @Test
  void allErasAcceptsValidDijkstraRankingBlock() {
    byte[] leiosCert = DijkstraIngestTest.cborUInt(5);
    byte[] block =
        DijkstraIngestTest.dijkstraBlock(
            DijkstraIngestTest.canonicalSegments(
                leiosCert, new CborWriter().writeNull().toByteArray()),
            Optional.empty());
    BlockView view = BlockView.decode(block);
    StoredBlock stored =
        new StoredBlock(
            500, view.header().slot(), view.headerHash(), view.header().rawHeader(), block);

    IngestBlock decoded = MultiEraBlockDecoder.allEras().decode(stored).orElseThrow();

    assertEquals(view.header().slot(), decoded.point().slot());
    assertArrayEquals(view.headerHash(), decoded.point().hash());
    assertTrue(decoded.transactions().isEmpty());
    assertArrayEquals(leiosCert, decoded.rbLeios().orElseThrow().leiosCertRaw().orElseThrow());
  }

  @Test
  void allErasSkipsDijkstraBodyHashMismatch() {
    byte[] wrongHash = new byte[32];
    java.util.Arrays.fill(wrongHash, (byte) 0x7f);
    byte[] block =
        DijkstraIngestTest.dijkstraBlock(
            DijkstraIngestTest.canonicalSegments(
                DijkstraIngestTest.cborUInt(5), new CborWriter().writeNull().toByteArray()),
            Optional.of(wrongHash));
    BlockView view = BlockView.decode(block);
    StoredBlock stored =
        new StoredBlock(
            501, view.header().slot(), view.headerHash(), view.header().rawHeader(), block);

    assertTrue(MultiEraBlockDecoder.allEras().decode(stored).isEmpty());
  }

  @Test
  void decodesAlonzoSegwitBlock() throws IOException {
    List<BlockTransaction> txs =
        MultiEraBlockDecoder.transactions(fixture("preview-alonzo-head.cbor")).orElseThrow();
    // The segwit (arm 5) envelope + the preConway tx-body domain decode a real Alonzo block; every
    // tx has a 32-byte id and well-formed outputs (legacy [address, value] form decodes).
    for (BlockTransaction btx : txs) {
      assertEquals(32, btx.tx().txId().length, "32-byte txId");
      for (Transaction.Output out : btx.tx().outputs()) {
        assertTrue(out.address().length > 0, "output address");
        assertTrue(out.value().coin() >= 0, "output coin");
      }
    }
  }
}
