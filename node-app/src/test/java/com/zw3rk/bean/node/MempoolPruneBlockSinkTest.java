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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link MempoolPruneBlockSink} — the fix for bean's orphaned-blocks bug: the multi-peer
 * follow path must prune the mempool when it adopts other nodes' blocks, or the mempool accumulates
 * already-on-chain txs and the forge produces invalid (orphaned) blocks.
 */
final class MempoolPruneBlockSinkTest {

  private static byte[] fixture(String path) throws IOException {
    try (InputStream in = MempoolPruneBlockSinkTest.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("missing fixture: " + path);
      }
      return in.readAllBytes();
    }
  }

  /**
   * Rebuild a standalone Conway tx CBOR ({@code [body, wits, is_valid, aux/null]}) from a block tx.
   */
  private static byte[] standalone(ConwayBlockBody.BlockTransaction bt) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(bt.bodyBytes())
            .writeEncoded(bt.witnessBytes())
            .writeBool(bt.valid());
    if (bt.auxBytes() != null) {
      w.writeEncoded(bt.auxBytes());
    } else {
      w.writeNull();
    }
    return w.toByteArray();
  }

  @Test
  void blockTxIdsExtractsConwayTransactionIds() throws IOException {
    List<byte[]> ids =
        MempoolPruneBlockSink.blockTxIds(fixture("/block/preview-conway-block-txs.cbor"));
    assertTrue(ids.size() > 0, "the fixture block carries transactions");
    for (byte[] id : ids) {
      assertEquals(32, id.length, "each tx id is a 32-byte hash");
    }
  }

  @Test
  void nonParsedEraBlockYieldsNoIdsSoTheSinkNeverWronglyPrunes() throws IOException {
    // The sink prunes only for the eras bean parses (Conway AND Dijkstra — both carry the four
    // Conway body segments). A non-parsed era (here Alonzo) must yield no ids: its segments are not
    // a Conway body, so decoding them would be wrong — no spurious prune.
    assertTrue(
        MempoolPruneBlockSink.blockTxIds(fixture("/block/preview-alonzo-block-txs.cbor")).isEmpty(),
        "a non-parsed-era block contributes no tx ids");
  }

  @Test
  void adoptingABlockDropsItsTransactionsFromTheMempool() throws IOException {
    byte[] rawBlock = fixture("/block/preview-conway-block-txs.cbor");
    BlockView view = BlockView.decode(rawBlock);
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
    Assumptions.assumeTrue(
        !body.transactions().isEmpty(),
        "fixture block carries no txs — removal path not exercised");

    // Seed a relaxed mempool with the block's own transactions ...
    Mempool mempool = Mempool.witnessesValid(10_000_000);
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      mempool.admit(standalone(bt));
    }
    assertTrue(mempool.snapshot().size() > 0, "block txs admitted to the mempool");

    // ... then adopt the block; the sink must drop exactly those txs (so the forge can't re-include
    // already-on-chain txs into an invalid block).
    new MempoolPruneBlockSink(mempool)
        .applyBlock(new LedgerPoint(view.header().slot(), view.headerHash()), rawBlock);
    assertEquals(0, mempool.snapshot().size(), "the adopted block's transactions are pruned");
  }

  // ---- Dijkstra (arm-8 Leios) ranking blocks — the magic-164 tip (#133 wedge) -------------------

  @Test
  void blockTxIdsExtractsDijkstraTransactionIds() throws IOException {
    // The magic-164 (Leios) tip is Dijkstra (arm 8). blockTxIds MUST extract a Dijkstra RB's
    // transactions (from its first four Conway body segments). The isConway()-only gate returned
    // nothing for EVERY Dijkstra block, so the follow path never pruned and the mempool wedged
    // full at the 4 MiB byte budget, rejecting all new submits (#133).
    byte[] dijkstra = dijkstraBlockCarryingConwayTxs();
    List<byte[]> conwayIds =
        MempoolPruneBlockSink.blockTxIds(fixture("/block/preview-conway-block-txs.cbor"));
    List<byte[]> dijkstraIds = MempoolPruneBlockSink.blockTxIds(dijkstra);
    assertTrue(dijkstraIds.size() > 0, "a Dijkstra RB's transactions are extracted");
    assertEquals(
        conwayIds.size(),
        dijkstraIds.size(),
        "the Dijkstra RB carries exactly the txs of its four Conway body segments");
    for (int i = 0; i < conwayIds.size(); i++) {
      assertArrayEquals(conwayIds.get(i), dijkstraIds.get(i), "tx id " + i + " matches");
    }
  }

  @Test
  void adoptingADijkstraBlockDropsItsTransactionsFromTheMempool() throws IOException {
    byte[] rawBlock = dijkstraBlockCarryingConwayTxs();
    BlockView view = BlockView.decode(rawBlock);
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments().subList(0, 4));
    Assumptions.assumeTrue(
        !body.transactions().isEmpty(), "fixture carries no txs — removal path not exercised");

    Mempool mempool = Mempool.witnessesValid(10_000_000);
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      mempool.admit(standalone(bt));
    }
    assertTrue(mempool.snapshot().size() > 0, "Dijkstra block txs admitted to the mempool");

    // Adopting the Dijkstra block must drop exactly those txs — the wedge fix: before #133 a
    // Dijkstra block pruned nothing, so the mempool only ever grew.
    new MempoolPruneBlockSink(mempool)
        .applyBlock(new LedgerPoint(view.header().slot(), view.headerHash()), rawBlock);
    assertEquals(
        0, mempool.snapshot().size(), "the adopted Dijkstra block's transactions are pruned");
  }

  @Test
  void announcingRbLeavesItsEbTxsButTheCertRbDrainsThem() throws IOException {
    // Q1 rework (approved): the former `adoptingABlockDrainsItsEbConfirmedTxs` fed an EB closure at
    // the adopted block's OWN slot and asserted it drained — which encoded the BUGGY announce-time
    // drain (MW4), because an EB's closure is keyed by its announce slot == its announcing RB's own
    // slot. This test instead pins the CORRECT certification-gated semantics: an EB's txs stay in
    // the
    // mempool at the ANNOUNCING RB and drain only at the direct-child CERT RB (upstream Dijkstra
    // Leios.hs applyLeiosClosure — the closure is confirmed exactly at the CertRB, never at
    // announcement).
    ConwayBlockBody ebSource =
        ConwayBlockBody.decode(
            BlockView.decode(fixture("/block/preview-conway-block-txs.cbor"))
                .bodySegments()
                .subList(0, 4));
    // T — a real Conway tx: admitted to the mempool as a full tx, but carried in the EB as its BODY
    // (an EB references tx bodies; ConwayTx.txId = Blake2b(body), the same key the mempool + the
    // drain use).
    ConwayBlockBody.BlockTransaction ebBt = ebSource.transactions().get(0);
    byte[] ebTxBody = ebBt.bodyBytes();

    Mempool mempool = Mempool.witnessesValid(10_000_000);
    mempool.admit(standalone(ebBt));
    assertEquals(1, mempool.snapshot().size(), "the EB-carried tx is in the mempool");

    long announceSlot = 500;
    long certSlot = 512;
    // Bean forged the EB, so its closure IS held at the announce slot (the worst case for MW4).
    EbFoldingBlockSink.ClosureResolver ebTxsForSlot =
        (slot, ebHash) -> slot == announceSlot ? Optional.of(List.of(ebTxBody)) : Optional.empty();

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            announceSlot,
            new byte[32],
            SyntheticLeiosBlocks.announcement(new byte[32], 4096),
            false,
            null,
            List.of());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            certSlot,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    java.util.function.Function<byte[], Optional<EbFoldingBlockSink.Announced>> parentAnnounceSlot =
        prevHash ->
            java.util.Arrays.equals(prevHash, announcer.headerHash())
                ? Optional.of(new EbFoldingBlockSink.Announced(announceSlot, new byte[32]))
                : Optional.empty();

    MempoolPruneBlockSink sink =
        new MempoolPruneBlockSink(mempool, ebTxsForSlot, parentAnnounceSlot);

    // (a) The announcing RB must NOT drain the EB's txs — the EB is only announced, not yet
    // certified.
    sink.applyBlock(new LedgerPoint(announceSlot, announcer.headerHash()), announcer.block());
    assertEquals(
        1,
        mempool.snapshot().size(),
        "an announcing RB leaves its announced (uncertified) EB's txs");

    // (b) The direct-child CertRB certifies the EB → its txs drain now (MW7, cert-gated).
    sink.applyBlock(new LedgerPoint(certSlot, certRb.headerHash()), certRb.block());
    assertEquals(0, mempool.snapshot().size(), "the certified EB's txs drain at the CertRB (MW7)");
  }

  @Test
  void syntheticEbPayloadsAreSkippedNotErrored() throws IOException {
    // The live prototype's EB payloads are synthetic sized blobs that do NOT decode as Conway txs
    // (testnet-wire.md). When such a payload is the closure of a CERTIFIED EB, the MW7 cert-time
    // drain must skip it harmlessly — ConwayTx.txId throws, we skip — never draining a real mempool
    // tx nor breaking the follow's prune.
    ConwayBlockBody src =
        ConwayBlockBody.decode(
            BlockView.decode(fixture("/block/preview-conway-block-txs.cbor"))
                .bodySegments()
                .subList(0, 4));
    Mempool mempool = Mempool.witnessesValid(10_000_000);
    mempool.admit(standalone(src.transactions().get(0)));

    long announceSlot = 600;
    long certSlot = 612;
    // The certified EB's "closure" is a synthetic, undecodable blob.
    EbFoldingBlockSink.ClosureResolver ebTxsForSlot =
        (slot, ebHash) ->
            slot == announceSlot
                ? Optional.of(List.of(new byte[] {0x00, 0x01, 0x02, 0x03}))
                : Optional.empty();

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            announceSlot,
            new byte[32],
            SyntheticLeiosBlocks.announcement(new byte[32], 4096),
            false,
            null,
            List.of());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            certSlot,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    java.util.function.Function<byte[], Optional<EbFoldingBlockSink.Announced>> parentAnnounceSlot =
        prevHash ->
            java.util.Arrays.equals(prevHash, announcer.headerHash())
                ? Optional.of(new EbFoldingBlockSink.Announced(announceSlot, new byte[32]))
                : Optional.empty();

    MempoolPruneBlockSink sink =
        new MempoolPruneBlockSink(mempool, ebTxsForSlot, parentAnnounceSlot);
    LedgerPoint certPoint = new LedgerPoint(certSlot, certRb.headerHash());
    assertDoesNotThrow(() -> sink.applyBlock(certPoint, certRb.block()));
    assertEquals(
        1,
        mempool.snapshot().size(),
        "a synthetic/undecodable EB payload drains nothing (skipped)");
  }

  /**
   * A Dijkstra (arm-8) ranking block that carries transactions: the real captured Dijkstra header
   * (rb-81117, so {@link BlockView#decode}'s {@code decodeDijkstra} path accepts it) over the four
   * Conway body segments of a tx-carrying Conway fixture, plus the two trailing Leios StrictMaybe
   * segments (both CBOR null). The body hash does not bind — the pruner never checks it; it reads
   * only segments 0-3 for tx ids, which is exactly the surface under test. (rb-81117 itself carries
   * no txs, so it cannot exercise the drop path on its own.)
   */
  private static byte[] dijkstraBlockCarryingConwayTxs() throws IOException {
    List<byte[]> conwaySegs =
        BlockView.decode(fixture("/block/preview-conway-block-txs.cbor")).bodySegments();
    byte[] dijkstraHeader = BlockView.decode(fixture("/leios/rb-81117-dijkstra.cbor")).headerCbor();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.DIJKSTRA_BLOCK) // cardanoBlock arm 8
        .writeArrayHeader(7) // header + 4 Conway body segments + 2 Leios StrictMaybe segments
        .writeEncoded(dijkstraHeader)
        .writeEncoded(conwaySegs.get(0))
        .writeEncoded(conwaySegs.get(1))
        .writeEncoded(conwaySegs.get(2))
        .writeEncoded(conwaySegs.get(3))
        .writeNull() // leios_cert = CBOR null
        .writeNull() // peras_cert = CBOR null
        .toByteArray();
  }
}
