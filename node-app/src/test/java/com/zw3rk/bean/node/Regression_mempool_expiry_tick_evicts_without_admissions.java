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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.mux.NodeFatal;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Prompt TTL eviction (owner decision 2026-11-02), the no-traffic half. Admissions evict expired
 * txs first; {@link MempoolExpiryTicker} does the same once per slot when nothing is admitted, so a
 * dead tx stops being held and diffused within a slot of its {@code invalid_hereafter} instead of
 * at the next adoption.
 */
final class Regression_mempool_expiry_tick_evicts_without_admissions {

  private static final long COIN = 2_000_000L;
  private static final long EXPIRY = 310;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** D's id: HC29 holds a tx under the hash of its body. */
  private static final byte[] D = MempoolTxs.txId(typedD());

  /** A mempool at tip 300 holding D (spends 0x0C, invalid_hereafter = EXPIRY), on {@code clock}. */
  private static Mempool holdingD(java.util.function.LongSupplier clock) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(new Transaction.Input(filled(32, 0x0C), 0), UtxoEntry.ofCoin(COIN));
    Mempool mempool = new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setCurrentSlot(300);
    mempool.setWallClockSlot(clock);
    assertTrue(mempool.add(MempoolTxs.of(typedD())), "fixture: D");
    return mempool;
  }

  private static Transaction typedD() {
    Transaction.Input in = new Transaction.Input(filled(32, 0x0C), 0);
    return new Transaction(
            Blake2b.hash256(new byte[] {4}),
            List.of(in),
            List.of(new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(COIN))),
            0L,
            0L,
            0L,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.of(EXPIRY)),
            MultiAsset.EMPTY);
  }

  private static MempoolExpiryTicker.FailureLog failures() {
    return new MempoolExpiryTicker.FailureLog(MempoolExpiryTicker.FAILURE_LOG_INTERVAL_NANOS);
  }

  @Test
  @DisplayName("(+) one tick at expiry removes D with no admission; one slot earlier it does not")
  void oneTickRemovesTheExpiredTx() {
    AtomicLong clock = new AtomicLong(EXPIRY - 1);
    Mempool mempool = holdingD(clock::get);
    assertEquals(0, MempoolExpiryTicker.tickOnce(mempool, failures()), "still valid at EXPIRY - 1");
    assertTrue(mempool.hasTx(D));
    assertEquals(1, mempool.forgeSnapshot().size(), "fixture: the forge view holds D");
    clock.set(EXPIRY);
    assertEquals(1, MempoolExpiryTicker.tickOnce(mempool, failures()));
    assertFalse(mempool.hasTx(D), "gone at EXPIRY (exclusive bound)");
    assertTrue(mempool.forgeSnapshot().isEmpty(), "the lock-free forge view is republished");
    assertTrue(mempool.expiryEvictionSummary().startsWith("evictions=1 (tick=1) txs=1"));
  }

  @Test
  @DisplayName("(+) the tick thread fires by itself, is a daemon, and declares the WS78 handler")
  void theTickThreadEvictsWithoutAdmissions() throws InterruptedException {
    AtomicLong clock = new AtomicLong(EXPIRY - 1);
    Mempool mempool = holdingD(clock::get);
    AtomicBoolean running = new AtomicBoolean(true);
    Thread tick = MempoolExpiryTicker.start(mempool, running::get, 10L);
    try {
      assertTrue(tick.isDaemon());
      assertEquals("mempool-expiry", tick.getName());
      assertSame(NodeFatal.HANDLER, tick.getUncaughtExceptionHandler());
      Thread.sleep(50);
      assertTrue(mempool.hasTx(D), "nothing expired: the tick leaves D alone");
      clock.set(EXPIRY);
      long deadline = System.nanoTime() + 5_000_000_000L;
      while (mempool.hasTx(D) && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
      assertFalse(mempool.hasTx(D), "the tick evicted D with no admission at all");
    } finally {
      running.set(false);
      tick.join(5_000);
    }
    assertFalse(tick.isAlive(), "the tick stops with the node");
  }

  @Test
  @DisplayName("(-) a failing eviction is logged and the tick goes on; it never halts the node")
  void aFailingTickIsSwallowed() {
    boolean[] broken = {false};
    AtomicLong clock = new AtomicLong(EXPIRY - 1);
    Mempool mempool =
        holdingD(
            () -> {
              if (broken[0]) {
                throw new IllegalStateException("clock unavailable");
              }
              return clock.get();
            });
    broken[0] = true;
    assertEquals(0, MempoolExpiryTicker.tickOnce(mempool, failures()), "the failure is contained");
    broken[0] = false;
    clock.set(EXPIRY);
    assertEquals(1, MempoolExpiryTicker.tickOnce(mempool, failures()), "the next tick works");
  }

  @Test
  @DisplayName("(-) a repeating tick failure logs once, then at most once a minute with a count")
  void aRepeatingFailureIsThrottled() {
    MempoolExpiryTicker.FailureLog log = new MempoolExpiryTicker.FailureLog(60_000_000_000L);
    RuntimeException boom = new IllegalStateException("boom");
    String first = log.record(0L, boom);
    assertTrue(first != null && first.contains("boom"), "the first failure is logged");
    assertEquals(null, log.record(1_000_000_000L, boom), "suppressed within the minute");
    assertEquals(null, log.record(59_000_000_000L, boom), "suppressed within the minute");
    String later = log.record(61_000_000_000L, boom);
    assertTrue(later != null && later.contains("2 more failures suppressed"), later);
    assertEquals(null, log.record(62_000_000_000L, boom), "the window restarts");
  }
}
