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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD130: the R1/R7 shadow verify ran its full revalidation inside {@code pruneConfirmed}'s own
 * monitor section, so the re-entrant monitor stayed held across revalidate()'s off-monitor phase-2
 * evaluation (M-GOD2) on exactly the ops posture that arms the shadow. The shadow now runs after
 * the section is left. The test parks the shadow at its off-monitor point and proves another
 * thread can take the monitor there.
 */
final class Regression_zd130_shadow_verify_runs_off_the_monitor {

  private static final long COIN = 2_000_000L;

  private static Mempool armed() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    byte[] id = new byte[32];
    base.put(new Transaction.Input(id, 0), UtxoEntry.ofCoin(COIN));
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setRevalNoopDetector(true);
    mempool.setRevalShadowEvery(1);
    mempool.setCurrentSlot(10);
    return mempool;
  }

  /** (+) While the R1 shadow is parked off the monitor, another thread takes the monitor. */
  @Test
  @Timeout(60)
  void theR1ShadowParksOffTheMonitor() throws Exception {
    Mempool mempool = armed();
    CountDownLatch arrived = new CountDownLatch(1);
    CountDownLatch go = new CountDownLatch(1);
    mempool.pauseNextOffMonitorPass(arrived, go);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<?> pruning = pool.submit(() -> mempool.pruneConfirmed(List.of(), List.of(), 11));
      assertTrue(
          arrived.await(30, TimeUnit.SECONDS), "the shadow never reached its off-monitor point");
      Future<Long> probe = pool.submit(mempool::revalNoopVerdicts); // a synchronized accessor
      assertEquals(1L, probe.get(10, TimeUnit.SECONDS), "the monitor was held across the shadow");
      go.countDown();
      pruning.get(30, TimeUnit.SECONDS);
    } finally {
      go.countDown();
      pool.shutdownNow();
    }
    assertEquals(0L, mempool.revalShadowDivergences(), "an honest no-op shadow agrees");
  }

  /**
   * (+) A transaction admitted by another thread while the shadow is parked off the monitor is not
   * a divergence: the before-set the shadow captured no longer describes the held set, so the
   * comparison is dropped and counted, and the admission stands.
   */
  @Test
  @Timeout(60)
  void aConcurrentAdmissionWhileTheShadowIsParkedIsNotADivergence() throws Exception {
    Mempool mempool = armed();
    CountDownLatch arrived = new CountDownLatch(1);
    CountDownLatch go = new CountDownLatch(1);
    mempool.pauseNextOffMonitorPass(arrived, go);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<?> pruning = pool.submit(() -> mempool.pruneConfirmed(List.of(), List.of(), 11));
      assertTrue(arrived.await(30, TimeUnit.SECONDS), "the shadow never reached its point");
      Future<Boolean> admit = pool.submit(() -> mempool.add(spendOfBase()));
      assertTrue(admit.get(10, TimeUnit.SECONDS), "the concurrent admission must succeed");
      go.countDown();
      pruning.get(30, TimeUnit.SECONDS);
    } finally {
      go.countDown();
      pool.shutdownNow();
    }
    assertEquals(0L, mempool.revalShadowDivergences(), "the other thread's admission is not ours");
    assertEquals(0L, mempool.revalShadowClockDivergences());
    assertEquals(1L, mempool.revalShadowSkipped(), "the comparison is dropped, visibly");
    assertEquals(1, mempool.size(), "the admission stands");
  }

  private static Mempool.Tx spendOfBase() {
    byte[] txId = new byte[32];
    java.util.Arrays.fill(txId, (byte) 0x44);
    Transaction t =
        new Transaction(
            txId,
            List.of(new Transaction.Input(new byte[32], 0)),
            List.of(new Transaction.Output(new byte[29], Transaction.Value.ada(COIN))),
            0L,
            0L,
            0L,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1L,
            List.of(),
            List.of());
    byte[] raw = new CborWriter().writeMapHeader(1).writeUInt(0).writeBytes(txId).toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] standalone =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(raw)
            .writeEncoded(wits)
            .writeNull()
            .toByteArray();
    return new Mempool.Tx(
        t,
        new WitnessSet(List.of()),
        raw,
        wits,
        null,
        standalone,
        true,
        standalone.length,
        LedgerValidator.WithdrawalRule.EXACT_DRAIN,
        List.of(TxLevelProjection.TxLevel.of(t, raw)));
  }
}
