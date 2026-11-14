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
package com.zw3rk.bean.consensus.utxo;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Instrumentation of the N2C {@code GetUTxOByAddress} full scans ({@link
 * SnapshotUtxoLsm#byAddress}).
 *
 * <p>The 2026-11-14 Leios-producer collapse: 142 flood wallets each asked for their own address,
 * every answer was a ~5.5 s full scan behind one single-flight gate, and the queue never drained
 * because clients gave up (300 s) and reconnected faster than the node could answer them. Nothing
 * in the node's log said so until the clients' connections were already being torn down. This class
 * makes the queue visible:
 *
 * <ul>
 *   <li>counters (requests, cache hits, scans, scan time, requests served by a scan, requests
 *       abandoned because their client was gone) and the current/maximum number of callers waiting
 *       for a scan — read by tests and the offline collapse harness;
 *   <li>one log line per scan when {@code -Dcardano.bean.n2c.utxoScanLog=true} (default off);
 *   <li>an unconditional backlog warning, at most once a minute, while {@link #BACKLOG_WARN_DEPTH}
 *       or more callers are waiting — the condition that preceded the collapse.
 * </ul>
 *
 * Lock-free; every method is cheap next to the scan it accounts for.
 */
final class ByAddressScanMetrics {

  /** System property that turns the per-scan log line on. */
  static final String LOG_PROPERTY = "cardano.bean.n2c.utxoScanLog";

  /** Waiting callers at or above which the rate-limited backlog warning fires. */
  static final int BACKLOG_WARN_DEPTH = 16;

  private static final long BACKLOG_LOG_EVERY_NANOS = TimeUnit.MINUTES.toNanos(1);

  private static final System.Logger LOG = System.getLogger(SnapshotUtxoLsm.class.getName());

  private final boolean perScanLog = Boolean.getBoolean(LOG_PROPERTY);
  private final LongAdder requests = new LongAdder();
  private final LongAdder cacheHits = new LongAdder();
  private final LongAdder scans = new LongAdder();
  private final LongAdder scanNanos = new LongAdder();
  private final LongAdder served = new LongAdder();
  private final LongAdder abandoned = new LongAdder();
  private final AtomicInteger waiting = new AtomicInteger();
  private final AtomicInteger maxWaiting = new AtomicInteger();
  private final AtomicLong lastBacklogLogNanos =
      new AtomicLong(System.nanoTime() - BACKLOG_LOG_EVERY_NANOS);

  /**
   * A point-in-time copy of the counters.
   *
   * @param requests by-address queries received (cache hits included, empty address sets not)
   * @param cacheHits queries answered from the PERF-10 memo without a scan
   * @param scans full UTxO scans run for by-address queries
   * @param scanNanos total wall time of those scans
   * @param served queries answered (or failed) by a scan
   * @param abandoned queries dropped without a scan because their client had gone
   * @param waiting callers waiting for a scan right now
   * @param maxWaiting the most callers ever seen waiting at once
   */
  record Stats(
      long requests,
      long cacheHits,
      long scans,
      long scanNanos,
      long served,
      long abandoned,
      int waiting,
      int maxWaiting) {}

  Stats snapshot() {
    return new Stats(
        requests.sum(),
        cacheHits.sum(),
        scans.sum(),
        scanNanos.sum(),
        served.sum(),
        abandoned.sum(),
        waiting.get(),
        maxWaiting.get());
  }

  void requested() {
    requests.increment();
  }

  void cacheHit() {
    cacheHits.increment();
  }

  void abandoned() {
    abandoned.increment();
  }

  /** A caller starts waiting for a scan; warns (rate-limited) when the queue is deep. */
  void enterWait() {
    int now = waiting.incrementAndGet();
    maxWaiting.accumulateAndGet(now, Math::max);
    if (now >= BACKLOG_WARN_DEPTH) {
      long t = System.nanoTime();
      long last = lastBacklogLogNanos.get();
      if (t - last >= BACKLOG_LOG_EVERY_NANOS && lastBacklogLogNanos.compareAndSet(last, t)) {
        Stats s = snapshot();
        LOG.log(
            System.Logger.Level.WARNING,
            "n2c utxo by-address backlog: "
                + now
                + " queries waiting for a full UTxO scan (scans="
                + s.scans()
                + ", mean scan "
                + (s.scans() == 0 ? 0 : TimeUnit.NANOSECONDS.toMillis(s.scanNanos() / s.scans()))
                + " ms, abandoned="
                + s.abandoned()
                + ")");
      }
    }
  }

  void exitWait() {
    waiting.decrementAndGet();
  }

  /**
   * One finished scan.
   *
   * @param batch queries the scan answered
   * @param dropped queries dropped at the scan's start because their client had gone
   * @param nanos the scan's wall time (restore-fence retries included)
   */
  void scanned(int batch, int dropped, long nanos) {
    scans.increment();
    scanNanos.add(nanos);
    served.add(batch);
    if (perScanLog) {
      LOG.log(
          System.Logger.Level.INFO,
          "n2c utxo by-address scan: answered="
              + batch
              + " dropped-closed="
              + dropped
              + " waiting="
              + waiting.get()
              + " took="
              + TimeUnit.NANOSECONDS.toMillis(nanos)
              + " ms");
    }
  }
}
