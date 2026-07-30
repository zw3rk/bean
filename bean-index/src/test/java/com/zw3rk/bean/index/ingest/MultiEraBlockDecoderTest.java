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
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The all-era ingest decode ({@link MultiEraBlockDecoder}) on <b>real</b> on-chain blocks: a Byron
 * main block (arm 1), a multi-tx Byron block, and an Alonzo segwit block (arm 5) — proving
 * bean-index can project pre-Conway eras into its neutral transaction model, the from-genesis
 * foundation. Byron is ada-only (no assets/datums/scripts); the segwit eras decode via the {@code
 * preConway} value domain. Fixtures are real chain blocks vendored from {@code ledger-byron}/{@code
 * node-app}.
 */
final class MultiEraBlockDecoderTest {

  @Test
  void byronAdaptationDelegatesPrivateValueConstructionToTheProvider() throws IOException {
    Path source =
        repositoryRoot()
            .resolve(
                "bean-index/src/main/java/com/zw3rk/bean/index/ingest/MultiEraBlockDecoder.java");
    String content = Files.readString(source);

    assertFalse(
        content.contains("import com.zw3rk.bean.ledger.conway.ConwayTx;"),
        "the consumer must not decode or manufacture a private transaction");
    assertFalse(
        content.contains("import com.zw3rk.bean.ledger.conway.Transaction;"),
        "the consumer must not name the private transaction value family");
    assertFalse(
        content.contains("import com.zw3rk.bean.ledger.conway.WitnessSet;"),
        "the consumer must not manufacture a private witness set");
    assertFalse(content.contains("new Transaction("), "no private transaction construction");
    assertFalse(content.contains("new Transaction."), "no private nested value construction");
    assertFalse(content.contains("new BlockTransaction("), "no private block wrapper construction");
  }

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

  private static Path repositoryRoot() {
    Path current = Path.of("").toAbsolutePath();
    while (current != null && !Files.isDirectory(current.resolve("bean-index"))) {
      current = current.getParent();
    }
    if (current == null) {
      throw new IllegalStateException("cannot locate repository root");
    }
    return current;
  }

  @Test
  void decodesByronMainBlock() throws IOException {
    List<LedgerIndexingProjection.IndexingView> txs =
        MultiEraBlockDecoder.transactions(fixture("mainnet-byron-block-1tx.cbor")).orElseThrow();
    assertEquals(1, txs.size(), "the 1-tx Byron main block");
    LedgerIndexingProjection.IndexingView btx = txs.get(0);
    assertTrue(btx.transaction().phase2Valid(), "Byron has no phase-2 — every tx is valid");
    assertEquals(32, btx.transaction().txId().length, "Byron TxId = Blake2b256(verbatim tx)");
    assertFalse(btx.transaction().inputs().isEmpty(), "Byron tx spends inputs");
    assertFalse(btx.transaction().outputs().isEmpty(), "Byron tx produces outputs");
    LedgerTransactionProjection.Output o = btx.transaction().outputs().get(0);
    assertTrue(o.address().length > 0, "Byron output carries a bootstrap address");
    assertTrue(o.value().lovelace() > 0, "Byron output carries lovelace");
    assertTrue(o.value().assets().isEmpty(), "Byron is ada-only — no native assets");
  }

  @Test
  void decodesByronMultiTxBlock() throws IOException {
    List<LedgerIndexingProjection.IndexingView> txs =
        MultiEraBlockDecoder.transactions(fixture("mainnet-byron-block-multitx.cbor"))
            .orElseThrow();
    assertEquals(3, txs.size(), "the multi-tx Byron block (3 txs)");
    txs.forEach(btx -> assertFalse(btx.transaction().outputs().isEmpty()));
  }

  @Test
  void projectsAByronOutputIntoAQueryableMatch() throws IOException {
    // End-to-end: decode a Byron block, fold it into the index, and resolve the output by its
    // bootstrap address — the from-genesis projection (pre-Conway eras become queryable Matches).
    List<LedgerIndexingProjection.IndexingView> txs =
        MultiEraBlockDecoder.transactions(fixture("mainnet-byron-block-1tx.cbor")).orElseThrow();
    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(new IngestBlock(new IndexPoint(1000, new byte[32]), 1, txs));
    byte[] address = txs.get(0).transaction().outputs().get(0).address();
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
    SettledBlockReader.Block stored =
        new SettledBlockReader.Block(
            500,
            new SettledBlockReader.Point(view.header().slot(), view.headerHash()),
            view.header().rawHeader(),
            block);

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
    SettledBlockReader.Block stored =
        new SettledBlockReader.Block(
            501,
            new SettledBlockReader.Point(view.header().slot(), view.headerHash()),
            view.header().rawHeader(),
            block);

    assertTrue(MultiEraBlockDecoder.allEras().decode(stored).isEmpty());
  }

  @Test
  void skipsFullShapedDijkstraBlockCleanly() {
    // A full-SHAPED arm-8 block — a header slot plus the four Conway body segments and the two
    // Leios
    // segments (announced EB + certificate) — is still SKIPPED (empty) by the projection, not
    // decoded, pre-freeze. bean-index dispatches on the union arm alone, so a well-formed Dijkstra
    // block is skipped without touching the header or segments (the old path eagerly ran
    // BlockView's
    // Dijkstra header/segment decode on every arm-8 block, only to discard the result here).
    byte[] fullShaped =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(8) // cardanoBlock arm 8 (Dijkstra)
            .writeArrayHeader(7) // header + 4 Conway segs + 2 Leios segs
            .writeArrayHeader(0) // header slot
            .writeArrayHeader(0) // transaction_bodies
            .writeArrayHeader(0) // transaction_witness_sets
            .writeMapHeader(0) // auxiliary_data_set
            .writeArrayHeader(0) // invalid_transactions
            .writeArrayHeader(0) // Leios announced EB
            .writeArrayHeader(0) // Leios certificate
            .toByteArray();
    assertTrue(
        MultiEraBlockDecoder.transactions(fullShaped).isEmpty(),
        "a full-shaped Dijkstra (arm 8) block is skipped, not decoded, pre-freeze");
  }

  @Test
  void skipsTruncatedDijkstraBlockCleanly() {
    // A TRUNCATED arm-8 block — the body array declares seven segments but the bytes stop after the
    // header slot — must also be skipped cleanly. Reading only the union arm never touches the
    // body,
    // so a short/truncated Dijkstra block (as a follower might forward mid-fork) no longer
    // underflows on a missing segment.
    byte[] truncated =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(8) // cardanoBlock arm 8 (Dijkstra)
            .writeArrayHeader(7) // claims 7 segments...
            .writeArrayHeader(0) // ...but only the header slot follows; the remaining 6 are missing
            .toByteArray();
    assertTrue(
        MultiEraBlockDecoder.transactions(truncated).isEmpty(),
        "a truncated Dijkstra (arm 8) block is skipped, not underflowed, pre-freeze");
  }

  @Test
  void decodesAlonzoSegwitBlock() throws IOException {
    List<LedgerIndexingProjection.IndexingView> txs =
        MultiEraBlockDecoder.transactions(fixture("preview-alonzo-head.cbor")).orElseThrow();
    // The segwit (arm 5) envelope + the preConway tx-body domain decode a real Alonzo block; every
    // tx has a 32-byte id and well-formed outputs (legacy [address, value] form decodes).
    for (LedgerIndexingProjection.IndexingView btx : txs) {
      assertEquals(32, btx.transaction().txId().length, "32-byte txId");
      for (LedgerTransactionProjection.Output out : btx.transaction().outputs()) {
        assertTrue(out.address().length > 0, "output address");
        assertTrue(out.value().lovelace() >= 0, "output coin");
      }
    }
  }

  @Test
  void eraProtoMajorTagPerArm() {
    // T5.4-E: each cardanoBlock union arm maps to its era's floor protocol major — the era tag the
    // accounting projection observes to detect hard-fork crossings (T5.4-F). Ground truth by
    // construction (the Era registry's protocolMajorLow, hand-listed here): Byron arms 0 (EBB) and
    // 1
    // (main) → 0, Shelley 2 → 2, Allegra 3 → 3, Mary 4 → 4, Alonzo 5 → 5, Babbage 6 → 7, Conway 7 →
    // 9, Dijkstra 8 → 12.
    assertEquals(0, MultiEraBlockDecoder.eraProtoMajorForArm(0), "Byron EBB (arm 0) → 0");
    assertEquals(0, MultiEraBlockDecoder.eraProtoMajorForArm(1), "Byron main (arm 1) → 0");
    assertEquals(2, MultiEraBlockDecoder.eraProtoMajorForArm(2), "Shelley (arm 2) → 2");
    assertEquals(3, MultiEraBlockDecoder.eraProtoMajorForArm(3), "Allegra (arm 3) → 3");
    assertEquals(4, MultiEraBlockDecoder.eraProtoMajorForArm(4), "Mary (arm 4) → 4");
    assertEquals(5, MultiEraBlockDecoder.eraProtoMajorForArm(5), "Alonzo (arm 5) → 5");
    assertEquals(7, MultiEraBlockDecoder.eraProtoMajorForArm(6), "Babbage (arm 6) → 7");
    assertEquals(9, MultiEraBlockDecoder.eraProtoMajorForArm(7), "Conway (arm 7) → 9");
    assertEquals(12, MultiEraBlockDecoder.eraProtoMajorForArm(8), "Dijkstra (arm 8) → 12");
    // Negative: an unknown future arm has no era, so the tag stays UNKNOWN_PROTO (not a silent 0).
    assertEquals(
        IngestBlock.UNKNOWN_PROTO,
        MultiEraBlockDecoder.eraProtoMajorForArm(9),
        "unknown future arm → UNKNOWN_PROTO");
  }

  @Test
  void preConwayBlockCarriesEraProtoMajorNotUnknown() throws IOException {
    // T5.4-E end-to-end: the pre-Conway ingest path now tags the block with
    // its
    // era's protocol major instead of UNKNOWN_PROTO, so a from-genesis fold can see the era change.
    // block() reads only the body/slot/hash/blockNo, so a dummy header/hash is sufficient here.
    IngestBlock byron =
        MultiEraBlockDecoder.block(storedBody(fixture("mainnet-byron-block-1tx.cbor"), 1L, 1000L))
            .orElseThrow();
    assertTrue(byron.hasProtoVersion(), "Byron main block is no longer UNKNOWN_PROTO");
    assertEquals(0, byron.protoMajor(), "Byron main block (arm 1) tags Byron floor major 0");

    IngestBlock alonzo =
        MultiEraBlockDecoder.block(storedBody(fixture("preview-alonzo-head.cbor"), 2L, 2000L))
            .orElseThrow();
    assertTrue(alonzo.hasProtoVersion(), "Alonzo segwit block is no longer UNKNOWN_PROTO");
    assertEquals(5, alonzo.protoMajor(), "Alonzo segwit block (arm 5) tags Alonzo floor major 5");
  }

  /** A provider block carrying only the era-tag-relevant fields (body/slot/hash/block number). */
  private static SettledBlockReader.Block storedBody(byte[] body, long blockNo, long slotNo) {
    return new SettledBlockReader.Block(
        blockNo, new SettledBlockReader.Point(slotNo, new byte[32]), new byte[0], body);
  }
}
