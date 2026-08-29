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
package com.zw3rk.bean.benchmark;

import com.zw3rk.bean.ledger.conway.Mempool;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * <b>The at-cap admission convoy</b> — the offline repro of the magic-164 stress producer's
 * 51&ndash;55&nbsp;s forge-readiness windows at a 10,000-tx count cap (2026-08-29; the documented
 * baseline for the same depth <em>below</em> the cap was ~2.2&nbsp;s).
 *
 * <p>Mechanism under test: with {@code maxTxCount} pinned and sheddable (relayed) transactions
 * held, every <em>accepted</em> admission takes {@code Mempool.admitWithEviction} — an O(pool)
 * scratch replay over the live base plus an O(pool) commit rebuild — i.e. one admission costs as
 * much as the whole adopt-path reconciliation pass, and holds the mempool monitor for it. The
 * monitor is a plain unfair {@code synchronized}, so concurrent admissions <em>barge</em> ahead of
 * the adopt-path reconcile ({@code pruneConfirmed}), whose wall time — the forge-readiness window —
 * becomes {@code k × admission + pass} instead of {@code pass}.
 *
 * <p>Three phases over one fixture (same held set, same live LSM base):
 *
 * <ol>
 *   <li><b>below-cap</b> — cap disarmed, admissions throttled to the live ingest rate: the
 *       reconcile wall time is the pass alone (the ~2.2&nbsp;s-baseline regime, scaled to this
 *       box);
 *   <li><b>at-cap-shed</b> — cap armed (today's default policy): admit threads hammer the shed path
 *       and the reconcile queues behind them — the regression;
 *   <li><b>at-cap-shed-oldest</b> — cap armed plus {@code setAtCapShedOldest(true)} (the I6
 *       incremental shed): each accepted admission evicts the oldest via the watched-input closure
 *       undo in O(closure), so the pool keeps churning at the inflow rate while the reconcile stays
 *       at the pass;
 *   <li><b>at-cap-reject</b> — cap armed plus {@code setAtCapReject(true)} (the I5 policy):
 *       admissions reject in O(candidate) and the reconcile collapses back to the pass.
 * </ol>
 *
 * <p>Run: {@code nix develop -c gradle :benchmark:mempoolAtCapConvoy [-PmempoolSize=10000]
 * [-PmempoolAdmitThreads=4] [-PmempoolPhaseMillis=15000]}.
 */
public final class MempoolAtCapConvoyMain {

  private static final long HUGE_BYTES = 8L << 30;

  private MempoolAtCapConvoyMain() {}

  public static void main(String[] args) throws Exception {
    int size = 10_000;
    // Enough fresh txs for the I6 phase, whose unthrottled ACCEPTED admissions churn the pool at
    // thousands/s (the other phases either throttle, or shed/reject slowly enough not to matter).
    int spare = 120_000;
    int admitThreads = 4;
    long phaseMillis = 15_000;
    long reconcileEveryMillis = 1_000;
    int belowCapRatePerSec = 200; // the live producer's measured ingest burst ceiling
    for (String a : args) {
      if (a.startsWith("--size=")) {
        size = Integer.parseInt(a.substring(7).trim());
      } else if (a.startsWith("--spare=")) {
        spare = Integer.parseInt(a.substring(8).trim());
      } else if (a.startsWith("--admit-threads=")) {
        admitThreads = Integer.parseInt(a.substring(16).trim());
      } else if (a.startsWith("--phase-millis=")) {
        phaseMillis = Long.parseLong(a.substring(15).trim());
      } else if (a.startsWith("--reconcile-every-millis=")) {
        reconcileEveryMillis = Long.parseLong(a.substring(25).trim());
      } else if (a.startsWith("--below-cap-rate=")) {
        belowCapRatePerSec = Integer.parseInt(a.substring(17).trim());
      } else {
        throw new IllegalArgumentException("unknown arg: " + a);
      }
    }
    System.err.println(
        "# building N=" + size + " mempool (+" + spare + " spare) over the LSM base …");
    try (MempoolBenchFixture.Fixture fx = MempoolBenchFixture.build(size, spare, HUGE_BYTES)) {
      Mempool mp = fx.mempool;
      System.err.println("# pre-building " + spare + " fresh txs …");
      byte[][] txs = new byte[spare][];
      for (int i = 0; i < spare; i++) {
        txs[i] = fx.spareTx(i);
      }
      int[] cursor = {0};
      System.out.println(
          "phase\tsolo_pass_ms\treconciles\trecon_p50_ms\trecon_p90_ms\trecon_max_ms\t"
              + "admits_attempted\tadmits_accepted\tadmit_p50_ms\tadmit_max_ms");

      // Phase 1 — below the cap, live-rate ingest: the window is the pass alone.
      mp.setMaxTxCount(0);
      mp.setAtCapReject(false);
      System.out.println(
          run(
              "below-cap",
              mp,
              txs,
              cursor,
              admitThreads,
              phaseMillis,
              reconcileEveryMillis,
              belowCapRatePerSec));

      // Phase 2 — at the cap, today's shed policy: each accepted admission is O(pool) and barges
      // ahead of the reconcile. This is the live regression.
      mp.setMaxTxCount(mp.size());
      System.out.println(
          run("at-cap-shed", mp, txs, cursor, admitThreads, phaseMillis, reconcileEveryMillis, 0));

      // Phase 3 — at the cap with the I6 incremental shed: each accepted admission evicts the
      // oldest in O(closure); the pool churns at the inflow rate and the reconcile stays at the
      // pass.
      mp.setAtCapShedOldest(true);
      System.out.println(
          run(
              "at-cap-shed-oldest",
              mp,
              txs,
              cursor,
              admitThreads,
              phaseMillis,
              reconcileEveryMillis,
              0));

      // Phase 3b — the same policy at the LIVE ingest rate: the deployment-shaped comparison
      // against phase 1 (same rate, below the cap). The unthrottled phase above measures graceful
      // degradation under a hammer; this one measures what the producer will actually see.
      System.out.println(
          run(
              "at-cap-shed-oldest-live",
              mp,
              txs,
              cursor,
              admitThreads,
              phaseMillis,
              reconcileEveryMillis,
              belowCapRatePerSec));
      mp.setAtCapShedOldest(false);

      // Phase 4 — at the cap with the I5 reject policy: admissions are O(candidate) again.
      mp.setAtCapReject(true);
      System.out.println(
          run(
              "at-cap-reject",
              mp,
              txs,
              cursor,
              admitThreads,
              phaseMillis,
              reconcileEveryMillis,
              0));
    }
  }

  /**
   * One phase: {@code admitThreads} platform threads admit fresh distinct txs (throttled to {@code
   * ratePerSec} total when positive, unthrottled when 0) while this thread plays the adopt path —
   * every {@code reconcileEveryMillis} it calls {@code pruneConfirmed} with foreign ids (always a
   * full O(pool) pass) and records the call's wall time, the offline analogue of the {@code
   * [forge-readiness]} unreconciled window. Reports the solo pass time first so the queue-wait
   * share of each window is visible by subtraction.
   */
  static String run(
      String phase,
      Mempool mp,
      byte[][] txs,
      int[] cursor,
      int admitThreads,
      long phaseMillis,
      long reconcileEveryMillis,
      int ratePerSec)
      throws InterruptedException {
    // Solo pass: the reconcile with no contention — the "scan itself" term.
    List<byte[]> foreign =
        List.of(
            MempoolBenchFixture.inputTxId(1_000_000),
            MempoolBenchFixture.inputTxId(1_000_001),
            MempoolBenchFixture.inputTxId(1_000_002));
    long soloNs = Long.MAX_VALUE;
    for (int i = 0; i < 3; i++) {
      long t0 = System.nanoTime();
      mp.pruneConfirmed(foreign, MempoolBenchFixture.SLOT);
      soloNs = Math.min(soloNs, System.nanoTime() - t0);
    }

    AtomicBoolean stop = new AtomicBoolean(false);
    AtomicInteger attempted = new AtomicInteger();
    AtomicInteger accepted = new AtomicInteger();
    AtomicInteger next = new AtomicInteger(cursor[0]);
    int limit = txs.length;
    long[] admitSamples = new long[1 << 18];
    AtomicInteger admitCount = new AtomicInteger();
    CountDownLatch started = new CountDownLatch(admitThreads);
    long perThreadDelayNanos = ratePerSec > 0 ? (1_000_000_000L * admitThreads) / ratePerSec : 0;
    Thread[] workers = new Thread[admitThreads];
    for (int t = 0; t < admitThreads; t++) {
      workers[t] =
          new Thread(
              () -> {
                started.countDown();
                long nextAt = System.nanoTime();
                while (!stop.get()) {
                  if (perThreadDelayNanos > 0) {
                    long now = System.nanoTime();
                    if (now < nextAt) {
                      java.util.concurrent.locks.LockSupport.parkNanos(nextAt - now);
                      continue;
                    }
                    nextAt = now + perThreadDelayNanos;
                  }
                  int i = next.getAndIncrement();
                  if (i >= limit) {
                    return; // spare exhausted — the phase result reports how far it got
                  }
                  long t0 = System.nanoTime();
                  Mempool.Result r = mp.admit(txs[i]);
                  long dt = System.nanoTime() - t0;
                  attempted.incrementAndGet();
                  if (r instanceof Mempool.Accepted) {
                    accepted.incrementAndGet();
                  }
                  int n = admitCount.getAndIncrement();
                  if (n < admitSamples.length) {
                    admitSamples[n] = dt;
                  }
                }
              },
              "admit-" + t);
      workers[t].start();
    }
    started.await();

    // The adopt thread: one reconcile per "block", timed wall-clock — the readiness window.
    long[] windows = new long[4096];
    int reconciles = 0;
    long deadline = System.nanoTime() + phaseMillis * 1_000_000L;
    while (System.nanoTime() < deadline) {
      long t0 = System.nanoTime();
      mp.pruneConfirmed(foreign, MempoolBenchFixture.SLOT);
      long dt = System.nanoTime() - t0;
      if (reconciles < windows.length) {
        windows[reconciles] = dt;
      }
      reconciles++;
      long sleepUntil = t0 + reconcileEveryMillis * 1_000_000L;
      long now = System.nanoTime();
      if (sleepUntil > now) {
        java.util.concurrent.locks.LockSupport.parkNanos(sleepUntil - now);
      }
    }
    stop.set(true);
    for (Thread w : workers) {
      w.join();
    }
    cursor[0] = Math.min(next.get(), limit);

    long[] recon = Arrays.copyOf(windows, Math.min(reconciles, windows.length));
    Arrays.sort(recon);
    int admits = Math.min(admitCount.get(), admitSamples.length);
    long[] admit = Arrays.copyOf(admitSamples, admits);
    Arrays.sort(admit);
    return phase
        + "\t"
        + ms(soloNs)
        + "\t"
        + reconciles
        + "\t"
        + ms(pct(recon, 50))
        + "\t"
        + ms(pct(recon, 90))
        + "\t"
        + ms(recon.length == 0 ? 0 : recon[recon.length - 1])
        + "\t"
        + attempted.get()
        + "\t"
        + accepted.get()
        + "\t"
        + ms(pct(admit, 50))
        + "\t"
        + ms(admit.length == 0 ? 0 : admit[admit.length - 1]);
  }

  private static long pct(long[] sortedAsc, int p) {
    if (sortedAsc.length == 0) {
      return 0;
    }
    int idx = (int) Math.ceil(p / 100.0 * sortedAsc.length) - 1;
    return sortedAsc[Math.max(0, Math.min(sortedAsc.length - 1, idx))];
  }

  private static String ms(long ns) {
    return String.format("%.1f", ns / 1_000_000.0);
  }
}
