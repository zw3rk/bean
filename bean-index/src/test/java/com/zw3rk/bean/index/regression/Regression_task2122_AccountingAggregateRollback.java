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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.index.EpochHistory;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingHistory;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * Regression (tasks #21/#22): the projection-local aggregates the reused {@link LedgerState}'s own
 * journal does <em>not</em> cover — the in-progress per-epoch transaction counter and the monotone
 * per-pool lifetime block accumulator — must roll back in lock-step with the ledger. A naive
 * running counter that ignored rollback would over-count txs (double-counting a re-folded block)
 * and leave the lifetime total permanently inflated after a reverted boundary tick. This pins the
 * per-block reversal journal: a rollback restores the tx counter (boundary reset included) and
 * subtracts back any lifetime addition an undone boundary made; a re-crossing then recomputes both.
 */
final class Regression_task2122_AccountingAggregateRollback {

  private static final HexFormat HEX = HexFormat.of();
  private static final long EPOCH = 100;
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final LongUnaryOperator EPOCH_OF = slot -> slot / EPOCH;

  private static final byte[] POOL_A = filled(28, 0xAA);
  private static final String POOL_A_HEX = HEX.formatHex(POOL_A);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] addr() {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) 0x22);
    return a;
  }

  private static Transaction tx(int txByte) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(addr(), Transaction.Value.ada(1L))),
        0L);
  }

  private static IngestBlock block(long slot, int hashByte, long blockNo, byte[] issuer, int nTx) {
    ConwayBlockBody.BlockTransaction[] bts = new ConwayBlockBody.BlockTransaction[nTx];
    for (int i = 0; i < nTx; i++) {
      bts[i] =
          new ConwayBlockBody.BlockTransaction(
              tx((hashByte << 4) | i),
              new byte[0],
              new WitnessSet(List.of()),
              new byte[0],
              null,
              true);
    }
    return new IngestBlock(
        new IndexPoint(slot, filled(32, hashByte)),
        blockNo,
        List.of(bts),
        9,
        0,
        issuer == null ? new byte[0] : issuer);
  }

  private static LedgerAccountingProjection projection(LedgerAccountingHistory history) {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 300L);
    ls.seedPots(new Pots(1_000L, 2_000L, 0L));
    return new LedgerAccountingProjection(ls, EPOCH_OF, MAX_SUPPLY, 8).retainHistoryIn(history);
  }

  @Test
  void rollbackAcrossABoundaryRestoresTxCounterAndLifetime() {
    LedgerAccountingHistory history = new LedgerAccountingHistory(8);
    LedgerAccountingProjection p = projection(history);

    p.apply(block(30_000, 0xA1, 1, POOL_A, 2)); // epoch 300, 2 txs, A block #1
    IngestBlock b2 = block(30_010, 0xA2, 2, POOL_A, 3); // epoch 300, 3 txs, A block #2
    p.apply(b2);
    assertEquals(5L, p.currentEpochTxCount(), "epoch-300 running tx count = 2 + 3");

    // Cross 300→301: epoch 300 retained (txCount 5, A=2 blocks), lifetime A=2, counter restarts.
    p.apply(block(30_100, 0xB1, 3, null, 4)); // epoch 301, 4 txs
    assertEquals(301L, p.currentEpoch());
    assertEquals(5L, history.epoch(300).orElseThrow().txCount());
    assertEquals(2L, p.lifetimeBlocksOf(POOL_A_HEX));
    assertEquals(4L, p.currentEpochTxCount());

    // Roll back into epoch 300 (undoing the tick): the tx counter must return to 5 (the
    // pre-boundary
    // value), and the lifetime addition of 2 must be subtracted back out.
    p.rollbackTo(b2.point());
    assertEquals(300L, p.currentEpoch(), "rollback dropped back into the just-completed epoch");
    assertEquals(5L, p.currentEpochTxCount(), "tx counter restored, not left at epoch-301's 4");
    assertEquals(0L, p.lifetimeBlocksOf(POOL_A_HEX), "the boundary's lifetime add was reverted");

    // Fold a THIRD epoch-300 block (1 tx), then re-cross: the retained txCount + lifetime
    // recompute.
    p.apply(block(30_020, 0xA3, 4, POOL_A, 1)); // now 6 txs, A=3 blocks this epoch
    assertEquals(6L, p.currentEpochTxCount());
    p.apply(block(30_101, 0xB2, 5, null, 0)); // re-cross 300→301
    EpochHistory e300 = history.epoch(300).orElseThrow();
    assertEquals(6L, e300.txCount(), "retained epoch-300 tx count overwritten (2+3+1)");
    assertEquals(3L, e300.blockCount(), "retained epoch-300 block count overwritten");
    assertEquals(
        3L, p.lifetimeBlocksOf(POOL_A_HEX), "lifetime recomputed: 3 A-blocks in epoch 300");
    assertEquals(1, history.size(), "no stale duplicate epoch entry");
  }

  @Test
  void rollbackWithinTheEpochRewindsOnlyTheTxCounter() {
    LedgerAccountingHistory history = new LedgerAccountingHistory(8);
    LedgerAccountingProjection p = projection(history);

    IngestBlock b1 = block(30_000, 0xA1, 1, POOL_A, 2); // 2 txs
    p.apply(b1);
    p.apply(block(30_010, 0xA2, 2, POOL_A, 3)); // +3 txs → 5
    assertEquals(5L, p.currentEpochTxCount());

    // Roll back the second block (no boundary crossed): the counter rewinds to b1's 2, lifetime
    // untouched (still empty — nothing has crossed a boundary).
    p.rollbackTo(b1.point());
    assertEquals(2L, p.currentEpochTxCount(), "counter rewound to just after b1");
    assertEquals(0L, p.lifetimeBlocksOf(POOL_A_HEX));
    assertEquals(1L, p.currentEpochBlocksOf(POOL_A_HEX), "only b1's A-block remains this epoch");
  }
}
