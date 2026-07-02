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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.MempoolPruneBlockSink;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for #133: on the magic-164 (Leios) chain the tip is <b>Dijkstra</b> (cardanoBlock arm
 * 8). {@code MempoolPruneBlockSink.blockTxIds} gated on {@code isConway()} alone, so it returned no
 * tx ids for every Dijkstra ranking block — the multi-peer follow path never pruned confirmed
 * transactions on block adoption. The mempool then only grew (decremented only by bean's own rare
 * RB forge), reached its 4&nbsp;MiB byte budget, and rejected every new submit with "mempool byte
 * budget exceeded" — wedging N2C/N2N admission (and starving the forge, which pulls from the same
 * mempool).
 *
 * <p>The fix opens the gate to {@code isParsed()} (Conway <em>or</em> Dijkstra) and decodes the
 * first four (Conway) body segments for either era. This regression asserts the consequence at the
 * public {@link MempoolPruneBlockSink#applyBlock} API: adopting a Dijkstra block drops exactly the
 * transactions it confirmed, so the mempool can no longer grow without bound. It asserts the
 * <em>specific</em> txs are gone (not merely that room exists), so it stays a true regression even
 * once the MW3 capacity-pressure eviction backstop is added.
 */
final class Regression_133_dijkstra_followed_block_drains_mempool {

  @Test
  void adoptingADijkstraRankingBlockPrunesItsConfirmedTransactions() throws IOException {
    byte[] rawBlock = dijkstraBlockCarryingConwayTxs();
    BlockView view = BlockView.decode(rawBlock);
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments().subList(0, 4));
    assertTrue(!body.transactions().isEmpty(), "the synthetic Dijkstra block carries transactions");

    // A relaxed mempool holding exactly the block's transactions (as a peer would have diffused
    // them before the block confirmed them on-chain).
    Mempool mempool = Mempool.witnessesValid(10_000_000);
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      mempool.admit(standalone(bt));
    }
    assertTrue(mempool.snapshot().size() > 0, "the block's txs are in the mempool pre-adoption");

    // Adopt the Dijkstra block. Pre-fix this pruned NOTHING (Dijkstra fell through the isConway
    // gate) and the mempool kept growing; post-fix the confirmed txs are removed.
    new MempoolPruneBlockSink(mempool)
        .applyBlock(new LedgerPoint(view.header().slot(), view.headerHash()), rawBlock);

    assertEquals(
        0,
        mempool.snapshot().size(),
        "a followed Dijkstra block's confirmed transactions are pruned from the mempool");
  }

  // ---- helpers ---------------------------------------------------------------------------------

  /**
   * A Dijkstra (arm-8) ranking block carrying transactions: the real captured Dijkstra header
   * (rb-81117, so {@link BlockView#decode} accepts it) over the four Conway body segments of a
   * tx-carrying Conway fixture, plus two CBOR-null Leios StrictMaybe segments. The pruner reads
   * only segments 0-3 for tx ids and never checks the body hash, so a non-binding body hash is
   * fine.
   */
  private static byte[] dijkstraBlockCarryingConwayTxs() throws IOException {
    List<byte[]> conwaySegs =
        BlockView.decode(fixture("/block/preview-conway-block-txs.cbor")).bodySegments();
    byte[] dijkstraHeader = BlockView.decode(fixture("/leios/rb-81117-dijkstra.cbor")).headerCbor();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.DIJKSTRA_BLOCK)
        .writeArrayHeader(7)
        .writeEncoded(dijkstraHeader)
        .writeEncoded(conwaySegs.get(0))
        .writeEncoded(conwaySegs.get(1))
        .writeEncoded(conwaySegs.get(2))
        .writeEncoded(conwaySegs.get(3))
        .writeNull()
        .writeNull()
        .toByteArray();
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

  private static byte[] fixture(String path) throws IOException {
    try (InputStream in =
        Regression_133_dijkstra_followed_block_drains_mempool.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("missing fixture: " + path);
      }
      return in.readAllBytes();
    }
  }
}
