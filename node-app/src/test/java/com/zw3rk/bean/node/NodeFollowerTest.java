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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The follow loop's rollback→storage wiring (H-6): a RollBackward rewinds the chain DB. */
final class NodeFollowerTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void rollBackToRewindsTheChainDbToThePoint(@TempDir Path dir) {
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] h1 = filled(32, 0x11);
    byte[] h2 = filled(32, 0x22);
    assertTrue(
        chainDb.addBlock(
            new ChainDb.Block(1, 10, h1, new byte[0], filled(4, 0x01), filled(8, 0xAA))));
    assertTrue(
        chainDb.addBlock(new ChainDb.Block(2, 20, h2, h1, filled(4, 0x02), filled(8, 0xBB))));
    assertArrayEquals(h2, chainDb.tip().orElseThrow().hash());

    // A RollBackward to h1's point rewinds the store to h1, dropping h2 (the one-shot follower
    // simply ignored RollBackward, so its store could never reflect a reorg).
    assertTrue(NodeFollower.rollBackTo(chainDb, Point.at(10, h1)), "rolls the chain DB back to h1");
    assertArrayEquals(h1, chainDb.tip().orElseThrow().hash(), "tip rewound to h1; h2 dropped");

    // A rollback to origin (a reorg below the whole stored chain) is declined, not silently lost.
    assertFalse(NodeFollower.rollBackTo(chainDb, Point.ORIGIN));
    chainDb.close();
  }

  /**
   * Regression: a block whose ledger apply fails (e.g. a transiently-truncated block-fetch) must
   * NOT be left persisted. Otherwise the follower resumes from the advanced ChainDb tip — past the
   * block — and its UTxOs are dropped from the overlay forever (the observed "missing UTxO" bug).
   * The block must stay un-persisted so it is re-fetched and re-applied.
   */
  @Test
  void aFailedLedgerApplyDoesNotAdvanceTheChainTip(@TempDir Path dir) {
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] h1 = filled(32, 0x11);
    byte[] h2 = filled(32, 0x22);
    assertTrue(
        chainDb.addBlock(
            new ChainDb.Block(1, 10, h1, new byte[0], filled(4, 0x01), filled(8, 0xAA))));

    ChainDb.Block b2 = new ChainDb.Block(2, 20, h2, h1, filled(4, 0x02), filled(8, 0xBB));
    BlockSink failingLedger =
        new BlockSink() {
          @Override
          public void applyBlock(LedgerPoint point, byte[] rawBlock) {
            throw new RuntimeException("transient block-decode failure");
          }

          @Override
          public void rollbackTo(LedgerPoint point) {}
        };

    assertThrows(
        RuntimeException.class,
        () ->
            NodeFollower.persistFollowedBlock(
                chainDb, failingLedger, new LedgerPoint(20, h2), b2, filled(8, 0xBB)));
    assertArrayEquals(
        h1,
        chainDb.tip().orElseThrow().hash(),
        "tip must stay at h1; a block whose ledger apply failed must not advance the chain");
    chainDb.close();
  }

  /**
   * Following a block must prune the mempool of the transactions it confirms. Without this, an
   * admitted transaction sits in the mempool forever, tombstoning its inputs — so a wallet that
   * re-selects an already-spent UTxO is told "input not found" on every retry.
   */
  @Test
  void followingABlockPrunesItsTransactionsFromTheMempool() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    byte[] txId = Blake2b.hash256(new byte[] {1});
    Transaction tx =
        new Transaction(txId, List.of(new Transaction.Input(filled(32, 0x0A), 0)), List.of(), 0);
    assertTrue(mempool.add(new Mempool.Tx(tx, new WitnessSet(List.of()), 100)), "tx admitted");
    assertEquals(1, mempool.size());

    // A block that confirms this transaction (same tx id) is adopted; the mempool must drop it.
    ConwayBlockBody block =
        new ConwayBlockBody(
            List.of(
                new ConwayBlockBody.BlockTransaction(
                    tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true)));
    NodeFollower.pruneMempool(mempool, block);

    assertEquals(0, mempool.size(), "the confirmed transaction is pruned");
    assertFalse(mempool.hasTx(txId), "and is no longer held");
  }
}
