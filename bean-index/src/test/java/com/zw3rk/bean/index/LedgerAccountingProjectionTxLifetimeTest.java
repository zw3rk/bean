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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * Tasks #21/#22: the projection captures a per-epoch <b>transaction count</b> into the retained
 * {@link EpochHistory} (reset at each boundary), and maintains a monotone per-pool <b>lifetime
 * block count</b> plus exposes the ledger's current-epoch counts. Synthetic ground truth: the tx
 * counts and issuers are known by construction, so the retained/accumulated values are
 * hand-verifiable — no oracle needed (the σ/reward math itself is pinned elsewhere).
 */
final class LedgerAccountingProjectionTxLifetimeTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final long EPOCH = 100; // small synthetic epoch length (slots)
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final LongUnaryOperator EPOCH_OF = slot -> slot / EPOCH;

  private static final byte[] POOL_A = filled(28, 0xAA);
  private static final byte[] POOL_B = filled(28, 0xBB);
  private static final String POOL_A_HEX = HEX.formatHex(POOL_A);
  private static final String POOL_B_HEX = HEX.formatHex(POOL_B);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  /** A minimal valid tx (one output) — the fold counts it toward the epoch's tx count. */
  private static Transaction tx(int txByte) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(baseAddress(0x11), Transaction.Value.ada(1L))),
        0L);
  }

  private static ConwayBlockBody.BlockTransaction btx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, new byte[0], new WitnessSet(List.of()), new byte[0], null, true);
  }

  /** A block carrying {@code nTx} transactions and an optional captured issuer. */
  private static IngestBlock block(long slot, int hashByte, long blockNo, byte[] issuer, int nTx) {
    ConwayBlockBody.BlockTransaction[] bts = new ConwayBlockBody.BlockTransaction[nTx];
    for (int i = 0; i < nTx; i++) {
      bts[i] = btx(tx((hashByte << 4) | i));
    }
    return new IngestBlock(
        new IndexPoint(slot, filled(32, hashByte)),
        blockNo,
        List.of(bts),
        9,
        0,
        issuer == null ? new byte[0] : issuer);
  }

  /** A seeded ledger at epoch 300 with empty σ + pots (enough to tick + retain history). */
  private static LedgerState seededLedger() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 300L);
    ls.seedPots(new Pots(1_000L, 2_000L, 0L));
    return ls;
  }

  private static LedgerAccountingProjection projection(LedgerAccountingHistory history) {
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(seededLedger(), EPOCH_OF, MAX_SUPPLY, 8);
    return history == null ? p : p.retainHistoryIn(history);
  }

  // ---- #21: per-epoch transaction count ---------------------------------------------------------

  @Test
  void capturesThePerEpochTxCountAtTheBoundaryAndResets() {
    LedgerAccountingHistory history = new LedgerAccountingHistory(8);
    LedgerAccountingProjection p = projection(history);

    // Epoch 300: three blocks carrying 2 + 3 + 1 = 6 transactions.
    p.apply(block(30_000, 0xA1, 1, POOL_A, 2));
    p.apply(block(30_010, 0xA2, 2, POOL_A, 3));
    p.apply(block(30_020, 0xA3, 3, POOL_B, 1));
    assertEquals(6L, p.currentEpochTxCount(), "the in-progress epoch's running tx count");
    assertTrue(history.isEmpty(), "nothing retained until a boundary is crossed");

    // A block in epoch 301 (with 4 txs) crosses the boundary → epoch 300 is retained with
    // txCount=6,
    // and the counter restarts and now holds epoch 301's 4 txs.
    p.apply(block(30_100, 0xB1, 4, null, 4));
    assertEquals(301L, p.currentEpoch());
    assertEquals(6L, history.epoch(300).orElseThrow().txCount(), "epoch-300 tx count retained");
    assertEquals(4L, p.currentEpochTxCount(), "the counter restarted for epoch 301");
  }

  @Test
  void unretainedInProgressEpochHasNoRetainedTxCount() {
    LedgerAccountingHistory history = new LedgerAccountingHistory(8);
    LedgerAccountingProjection p = projection(history);
    p.apply(block(30_000, 0xA1, 1, POOL_A, 5));
    // No boundary crossed ⇒ epoch 300 is still in progress, not retained; the count is live only.
    assertTrue(history.epoch(300).isEmpty(), "the current epoch is not retained");
    assertEquals(5L, p.currentEpochTxCount());
  }

  // ---- #22: current-epoch + lifetime block counts ----------------------------------------------

  @Test
  void accumulatesLifetimeBlocksAcrossBoundariesAndTracksCurrentEpoch() {
    LedgerAccountingProjection p = projection(null);

    // Epoch 300: A makes 2 blocks, B makes 1.
    p.apply(block(30_000, 0xA1, 1, POOL_A, 0));
    p.apply(block(30_010, 0xA2, 2, POOL_A, 0));
    p.apply(block(30_020, 0xA3, 3, POOL_B, 0));
    assertEquals(2L, p.currentEpochBlocksOf(POOL_A_HEX), "A's current-epoch (nesBcur) count");
    assertEquals(1L, p.currentEpochBlocksOf(POOL_B_HEX), "B's current-epoch count");
    assertEquals(0L, p.lifetimeBlocksOf(POOL_A_HEX), "lifetime accrues only at the boundary");

    // Cross 300→301: the completed epoch's counts fold into the lifetime totals.
    p.apply(block(30_100, 0xB1, 4, POOL_A, 0)); // epoch 301, A makes 1 block
    assertEquals(2L, p.lifetimeBlocksOf(POOL_A_HEX), "A's epoch-300 blocks now lifetime");
    assertEquals(1L, p.lifetimeBlocksOf(POOL_B_HEX));
    assertEquals(1L, p.currentEpochBlocksOf(POOL_A_HEX), "A's epoch-301 block, current only");
    assertEquals(0L, p.currentEpochBlocksOf(POOL_B_HEX), "B made no epoch-301 block");

    // Cross 301→302: A's single epoch-301 block accumulates onto the lifetime total.
    p.apply(block(30_200, 0xC1, 5, null, 0));
    assertEquals(3L, p.lifetimeBlocksOf(POOL_A_HEX), "2 (epoch 300) + 1 (epoch 301)");
    assertEquals(1L, p.lifetimeBlocksOf(POOL_B_HEX));
    assertEquals(Map.of(POOL_A_HEX, 3L, POOL_B_HEX, 1L), p.lifetimeBlocks());
  }

  @Test
  void poolThatNeverProducedHasZeroCurrentAndLifetimeBlocks() {
    LedgerAccountingProjection p = projection(null);
    p.apply(block(30_000, 0xA1, 1, POOL_A, 0));
    p.apply(block(30_100, 0xB1, 2, null, 0)); // cross a boundary
    String never = HEX.formatHex(filled(28, 0xEE));
    assertEquals(0L, p.currentEpochBlocksOf(never), "a pool that never issued");
    assertEquals(0L, p.lifetimeBlocksOf(never));
    assertFalse(p.lifetimeBlocks().containsKey(never), "absent from the lifetime map entirely");
  }
}
