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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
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
  void adoptingABlockDrainsItsEbConfirmedTxs() throws IOException {
    // rb-81117 is a Dijkstra RB with an EMPTY body — so a mempool tx that drains on adopting it was
    // confirmed inside the RB's referenced Endorser Block (via the ebTxsForSlot feeder, MW4/#131),
    // not the ranking block itself. This isolates the EB-drain path from the RB-drain path.
    byte[] rawBlock = fixture("/leios/rb-81117-dijkstra.cbor");
    BlockView view = BlockView.decode(rawBlock);
    Assumptions.assumeTrue(
        ConwayBlockBody.decode(view.bodySegments().subList(0, 4)).transactions().isEmpty(),
        "rb-81117 must have an empty RB body to isolate the EB-drain path");

    // T — a real Conway tx: admitted to the mempool as a full tx, but carried in the EB as its BODY.
    // An EB references tx bodies (ConwayTx.txId = Blake2b(body)), the same key the mempool +
    // UtxoBlockDiff.applyEndorserTx use — so the drain matches what the fold applies.
    ConwayBlockBody ebSource =
        ConwayBlockBody.decode(
            BlockView.decode(fixture("/block/preview-conway-block-txs.cbor"))
                .bodySegments()
                .subList(0, 4));
    ConwayBlockBody.BlockTransaction ebBt = ebSource.transactions().get(0);
    byte[] ebTxBody = ebBt.bodyBytes();

    Mempool mempool = Mempool.witnessesValid(10_000_000);
    mempool.admit(standalone(ebBt));
    assertEquals(1, mempool.snapshot().size(), "the EB-confirmed tx is in the mempool");

    LedgerPoint point = new LedgerPoint(view.header().slot(), view.headerHash());

    // Control — RB-only drain (no EB feeder): rb-81117's empty body drains nothing, so T remains.
    // This is exactly the from-genesis EB-gap: the tx landed via an EB the follow never applied.
    new MempoolPruneBlockSink(mempool).applyBlock(point, rawBlock);
    assertEquals(1, mempool.snapshot().size(), "RB-only drain leaves the EB-confirmed tx (the gap)");

    // MW4 — with the EB feeder returning T's body for the RB's slot: T drains.
    new MempoolPruneBlockSink(mempool, s -> Optional.of(List.of(ebTxBody)))
        .applyBlock(point, rawBlock);
    assertEquals(0, mempool.snapshot().size(), "the EB-confirmed tx is drained via the feeder (MW4)");
  }

  @Test
  void syntheticEbPayloadsAreSkippedNotErrored() throws IOException {
    // The live prototype's EB payloads are synthetic sized blobs that do NOT decode as Conway txs
    // (testnet-wire.md). Feeding them must be a harmless no-op — ConwayTx.txId throws, we skip — and
    // must never drain a real mempool tx nor break the follow's prune.
    byte[] rawBlock = fixture("/leios/rb-81117-dijkstra.cbor");
    BlockView view = BlockView.decode(rawBlock);
    ConwayBlockBody src =
        ConwayBlockBody.decode(
            BlockView.decode(fixture("/block/preview-conway-block-txs.cbor"))
                .bodySegments()
                .subList(0, 4));
    Mempool mempool = Mempool.witnessesValid(10_000_000);
    mempool.admit(standalone(src.transactions().get(0)));
    LedgerPoint point = new LedgerPoint(view.header().slot(), view.headerHash());

    MempoolPruneBlockSink sink =
        new MempoolPruneBlockSink(
            mempool, s -> Optional.of(List.of(new byte[] {0x00, 0x01, 0x02, 0x03})));
    assertDoesNotThrow(() -> sink.applyBlock(point, rawBlock));
    assertEquals(
        1, mempool.snapshot().size(), "a synthetic/undecodable EB payload drains nothing (skipped)");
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
