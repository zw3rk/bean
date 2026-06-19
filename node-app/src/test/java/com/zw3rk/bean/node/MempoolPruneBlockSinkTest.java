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
  void nonConwayBlockYieldsNoIdsSoTheSinkNeverWronglyPrunes() throws IOException {
    // The sink only prunes for the Conway tip; an Alonzo block must yield no ids (no spurious
    // prune).
    assertTrue(
        MempoolPruneBlockSink.blockTxIds(fixture("/block/preview-alonzo-block-txs.cbor")).isEmpty(),
        "a non-Conway block contributes no tx ids");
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
}
