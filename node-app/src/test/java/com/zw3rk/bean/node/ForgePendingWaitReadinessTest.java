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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.node.ForgeSyncGate.BestCandidateTip;
import com.zw3rk.bean.node.forge.ForgePendingWait;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Adoption appends first and reconciles the mempool after. The pending-block wait must therefore
 * hold for the mempool's reconciled point at the new tip, or the real {@code
 * composeMempoolReadiness} gate behind it sees an unreconciled mempool the instant the tip moves.
 */
final class ForgePendingWaitReadinessTest {

  private static final long LED_SLOT = 111;
  private static final long PENDING_SLOT = 108;

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Mempool armed() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(new Transaction.Input(filled(1), 0), UtxoEntry.ofCoin(10_000_000L));
    return new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
  }

  private static ChainDb chain(Path dir) throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    assertTrue(
        db.addBlock(
            new ChainDb.Block(0, 100, filled(0xA0), filled(0), new byte[] {1}, new byte[] {2})));
    return db;
  }

  private static BestCandidateTip pending() {
    return new BestCandidateTip(
        new SelectView(1, PENDING_SLOT, new byte[0], 0, new byte[0]), filled(0xB0));
  }

  private static void adoptAfter(ChainDb db, long ms) {
    Thread.ofPlatform()
        .start(
            () -> {
              sleep(ms);
              db.addBlock(
                  new ChainDb.Block(
                      1, PENDING_SLOT, filled(0xB0), filled(0xA0), new byte[] {1}, new byte[] {2}));
            });
  }

  private static void sleep(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static ForgeLoop.ForgeableGate gate(
      ChainDb db, Mempool mempool, boolean emptyOnUnreconciled, long waitMs) {
    return ForgePendingWait.wrap(
        ProducerWiring.composeMempoolReadiness(null, mempool, emptyOnUnreconciled),
        db,
        ForgePendingWaitReadinessTest::pending,
        s -> Long.MAX_VALUE / 2,
        () -> 0L,
        ProducerWiring.mempoolReadiness(mempool),
        waitMs,
        new ForgePendingWait.Stats());
  }

  @Test
  void adoptedAndReconciledWithinTheBudgetForgesAFullBlockOnTheNewTip(@TempDir Path dir)
      throws Exception {
    ChainDb db = chain(dir);
    Mempool mempool = armed();
    mempool.publishRevalidatedAt(new LedgerPoint(100, filled(0xA0)));
    adoptAfter(db, 50);
    // The sinks run after the append: the mempool catches up 150 ms later.
    Thread.ofPlatform()
        .start(
            () -> {
              sleep(200);
              mempool.publishRevalidatedAt(new LedgerPoint(PENDING_SLOT, filled(0xB0)));
            });

    long t0 = System.nanoTime();
    ForgeLoop.Verdict v = gate(db, mempool, true, 3_000).decide(LED_SLOT, db.tip());

    assertTrue(v.forge());
    assertFalse(v.emptyBody(), "reconciled in time: a full block");
    assertArrayEquals(filled(0xB0), v.tip().orElseThrow().hash(), "on the new tip");
    assertTrue(
        (System.nanoTime() - t0) / 1_000_000L < 2_500, "woken by the publish, not timed out");
  }

  @Test
  void adoptedButReconcileTooSlowForgesEmptyOnTheNewTipWhenAllowed(@TempDir Path dir)
      throws Exception {
    ChainDb db = chain(dir);
    Mempool mempool = armed();
    mempool.publishRevalidatedAt(new LedgerPoint(100, filled(0xA0)));
    adoptAfter(db, 20);

    ForgeLoop.Verdict v = gate(db, mempool, true, 300).decide(LED_SLOT, db.tip());

    assertTrue(v.forge(), "a block on the new tip beats skipping");
    assertTrue(v.emptyBody());
    assertArrayEquals(filled(0xB0), v.tip().orElseThrow().hash());
  }

  @Test
  void adoptedButReconcileTooSlowSkipsWithoutTheEmptyFlag(@TempDir Path dir) throws Exception {
    ChainDb db = chain(dir);
    Mempool mempool = armed();
    mempool.publishRevalidatedAt(new LedgerPoint(100, filled(0xA0)));
    adoptAfter(db, 20);

    ForgeLoop.Verdict v = gate(db, mempool, false, 300).decide(LED_SLOT, db.tip());

    assertFalse(v.forge(), "today's skip is unchanged without -DemptyOnUnreconciled");
  }
}
