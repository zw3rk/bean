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
 * Defect B (the leios empty-forge investigation, 2026-07-16) — the block-adoption / rollback wiring.
 * {@link MempoolPruneBlockSink} drains the txs an adopted block confirms; if that block is then
 * <b>abandoned</b> (reorged away — the #171 equal-height self-abandon on leios, or any fork switch)
 * its txs must <b>return to the mempool</b>, not vanish forever. Pins that {@code
 * MempoolPruneBlockSink.rollbackTo} calls {@link Mempool#reAdmitDrainedAbove} so a drained tx whose
 * confirming block sits above the rolled-back-to point is re-admitted, while a shallower rollback
 * that leaves the confirming block on the kept chain does not resurrect it (no double-forge).
 *
 * <p>Reuses the #133 synthetic Dijkstra (arm-8) block machinery: a real captured Dijkstra header
 * over the four Conway body segments of a tx-carrying fixture.
 */
final class Regression_leios_empty_forge_abandon_readmits_via_prune_sink {

  @Test
  void abandonedBlocksConfirmedTxsReturnToTheMempoolOnRollback() throws IOException {
    byte[] rawBlock = dijkstraBlockCarryingConwayTxs();
    BlockView view = BlockView.decode(rawBlock);
    long blockSlot = view.header().slot();
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments().subList(0, 4));
    assertTrue(!body.transactions().isEmpty(), "the synthetic Dijkstra block carries transactions");

    Mempool mempool = Mempool.witnessesValid(10_000_000);
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      mempool.admit(standalone(bt));
    }
    int held = mempool.snapshot().size();
    assertTrue(held > 0, "the block's txs are in the mempool pre-adoption");

    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    // Adopt the block at its slot: its txs are drained (recorded with the block slot as confirming).
    sink.applyBlock(new LedgerPoint(blockSlot, view.headerHash()), rawBlock);
    assertEquals(0, mempool.snapshot().size(), "confirmed txs drained on adoption");

    // The block is abandoned — a reorg rolls bean's chain back to the block's parent. Its txs must
    // return so they can be re-forged / re-diffused and eventually land (defect B).
    sink.rollbackTo(new LedgerPoint(blockSlot - 1, view.headerHash()));
    assertEquals(
        held,
        mempool.snapshot().size(),
        "the abandoned block's confirmed txs return to the mempool");
  }

  @Test
  void aRollbackThatKeepsTheConfirmingBlockDoesNotResurrectItsTxs() throws IOException {
    byte[] rawBlock = dijkstraBlockCarryingConwayTxs();
    BlockView view = BlockView.decode(rawBlock);
    long blockSlot = view.header().slot();
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments().subList(0, 4));

    Mempool mempool = Mempool.witnessesValid(10_000_000);
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      mempool.admit(standalone(bt));
    }
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    sink.applyBlock(new LedgerPoint(blockSlot, view.headerHash()), rawBlock);
    assertEquals(0, mempool.snapshot().size());

    // A rollback that stops AT the confirming block's slot leaves it on the kept chain — its txs are
    // genuinely confirmed and must NOT be re-admitted (that would double-forge them).
    sink.rollbackTo(new LedgerPoint(blockSlot, view.headerHash()));
    assertEquals(0, mempool.snapshot().size(), "a kept confirming block's txs stay drained");
  }

  // ---- helpers (mirrors Regression_133) --------------------------------------------------------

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
        Regression_leios_empty_forge_abandon_readmits_via_prune_sink.class.getResourceAsStream(
            path)) {
      if (in == null) {
        throw new IOException("missing fixture: " + path);
      }
      return in.readAllBytes();
    }
  }
}
