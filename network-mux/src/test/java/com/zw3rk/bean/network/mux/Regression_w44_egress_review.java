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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The independent review of the w44 egress scheduler (2026-11-02, probes P2, P3, P5 in
 * bean-agent-work/review-w44-egress): each survived a mutation of the scheduler that the unit tests
 * missed. P1 (unbounded express debt) is {@code
 * EgressBudgetTest#expressDebtIsBoundedBeyondItALocalRootQueuesAtTheHead}.
 */
final class Regression_w44_egress_review {

  /** Drops writes; records a close. */
  static final class Bearer implements MuxBearer {
    final AtomicBoolean closed = new AtomicBoolean();

    @Override
    public void readFully(byte[] dst, int off, int len) {
      throw new MuxException("egress-only");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {
      if (closed.get()) {
        throw new MuxException("closed");
      }
    }

    @Override
    public void close() {
      closed.set(true);
    }
  }

  /**
   * P2: a multi-chunk scheduled reply that waits at the budget is scheduling, not a peer stall. The
   * drain watchdog allows 300 ms + 5 ms per chunk here; the reply needs about 2.7 s of budget.
   * Without the wait credited the watchdog closed this healthy connection after about 516 ms.
   */
  @Test
  @Timeout(60)
  void aBudgetWaitNeverTripsTheDrainWatchdog() {
    EgressBudget b = new EgressBudget(new EgressBudget.Config(40_000, 16_384, 0, 0, 0, true, 1L));
    Bearer bearer = new Bearer();
    Mux m = new Mux(bearer, 300);
    m.egressConnection(b.register(EgressRule.fixed(EgressTier.REST)));
    byte[] msg = new byte[10 * Mux.MAX_SDU_PAYLOAD];
    long t0 = System.nanoTime();
    m.writeSdu(MiniProtocolId.BLOCK_FETCH.number(), true, msg, 0, msg.length);
    long took = System.nanoTime() - t0;
    assertTrue(took > TimeUnit.MILLISECONDS.toNanos(1500), "the budget paced it: " + took);
    assertFalse(bearer.closed.get(), "the drain watchdog closed a healthy connection");
    m.close();
  }

  /**
   * P3: no lost wake-ups. 40 writers across every tier (and unranked, and the slice) share a
   * saturated budget with the floor and rotation on; each must keep moving. A lost wake-up parks a
   * writer until its 7 s refresh.
   */
  @Test
  @Timeout(120)
  void everyQueuedWriterIsWokenWithoutWaitingForItsRefresh() throws Exception {
    EgressBudget b =
        new EgressBudget(
            new EgressBudget.Config(
                2_000_000, 65_536, 15, 10, TimeUnit.SECONDS.toNanos(1), false, 3L));
    EgressTier[] tiers = EgressTier.values();
    int writers = 40;
    int perWriter = 20;
    List<Thread> ts = new ArrayList<>();
    AtomicReference<Throwable> err = new AtomicReference<>();
    long[] maxGap = new long[writers];
    CountDownLatch start = new CountDownLatch(1);
    for (int i = 0; i < writers; i++) {
      final int k = i;
      Mux m = new Mux(new Bearer());
      m.egressConnection(b.register(i % 7 == 6 ? null : EgressRule.fixed(tiers[i % tiers.length])));
      boolean slice = i % 5 == 4;
      Thread t =
          new Thread(
              () -> {
                try {
                  start.await();
                  byte[] chunk = new byte[Mux.MAX_SDU_PAYLOAD];
                  long last = System.nanoTime();
                  for (int j = 0; j < perWriter; j++) {
                    m.writeSdu(
                        slice ? MiniProtocolId.TX_SUBMISSION2.number() : 3,
                        !slice,
                        chunk,
                        0,
                        chunk.length);
                    long now = System.nanoTime();
                    maxGap[k] = Math.max(maxGap[k], now - last);
                    last = now;
                  }
                } catch (Throwable e) {
                  err.set(e);
                }
              });
      ts.add(t);
      t.start();
    }
    start.countDown();
    for (Thread t : ts) {
      t.join();
    }
    assertNull(err.get());
    long gap = 0;
    for (long g : maxGap) {
      gap = Math.max(gap, g);
    }
    assertTrue(gap < TimeUnit.SECONDS.toNanos(6), "a writer stalled " + gap + " ns: lost wake-up");
  }

  /** P5: writers parked at the budget (scheduled lane and slice) fail fast when the mux closes. */
  @Test
  @Timeout(30)
  void aClosingMuxReleasesItsParkedWriters() throws Exception {
    AtomicLong clock = new AtomicLong(0); // frozen: never granted
    EgressBudget b =
        new EgressBudget(new EgressBudget.Config(1000, 1000, 15, 0, 0, false, 7L), clock::get);
    Mux m = new Mux(new Bearer());
    m.egressConnection(b.register(EgressRule.fixed(EgressTier.REST)));
    m.writeSdu(3, true, new byte[900], 0, 900); // saturate the budget
    m.writeSdu(4, false, new byte[900], 0, 900); // and the slice
    AtomicReference<Throwable> e1 = new AtomicReference<>();
    AtomicReference<Throwable> e2 = new AtomicReference<>();
    Thread a =
        new Thread(
            () -> {
              try {
                m.writeSdu(3, true, new byte[500], 0, 500);
              } catch (Throwable t) {
                e1.set(t);
              }
            });
    Thread s =
        new Thread(
            () -> {
              try {
                m.writeSdu(4, false, new byte[500], 0, 500);
              } catch (Throwable t) {
                e2.set(t);
              }
            });
    a.start();
    s.start();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (b.queuedForTest() == 0 && System.nanoTime() < deadline) {
      Thread.sleep(5);
    }
    Thread.sleep(100);
    assertTrue(a.isAlive() && s.isAlive(), "both parked");
    m.close();
    a.join(5000);
    s.join(5000);
    assertFalse(a.isAlive());
    assertFalse(s.isAlive());
    assertTrue(e1.get() instanceof MuxException, String.valueOf(e1.get()));
    assertTrue(e2.get() instanceof MuxException, String.valueOf(e2.get()));
  }
}
