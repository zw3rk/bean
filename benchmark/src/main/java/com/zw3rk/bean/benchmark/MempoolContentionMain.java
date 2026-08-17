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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>Mempool monitor-contention driver</b> — quantifies suspect #1 of the sustained-load RCA: the
 * single {@code synchronized} object monitor that guards <em>every</em> {@code Mempool} operation
 * ({@code Mempool.java:58}). Piece C made the N2N <em>serve</em> lock-free ({@code serveSnapshot}),
 * but N2C {@code admit} ingest is still {@code synchronized} and unbounded, and it contends on the
 * monitor with the adopt-path {@code revalidate}. This driver measures, at N = 100k, how long an
 * ingest {@code admit} blocks when a {@code revalidate} storm runs on another thread — i.e. does
 * ingest actually starve adopt (and vice-versa), and by how much.
 *
 * <p>Design: one "adopt" platform thread loops {@code revalidate()} (each call holds the monitor
 * for an O(mempool) overlay rebuild + scan). One "ingest" platform thread loops {@code
 * admit(freshTx)} and records each call's wall latency. We report the ingest latency distribution
 * (p50/p99/max/mean) (a) BASELINE — adopt thread idle — and (b) CONTENDED — adopt thread storming —
 * plus how many revalidate passes the adopt thread completed in each phase. The gap is the
 * monitor-wait tax the single lock imposes; the drop in adopt throughput when ingest is active is
 * the reciprocal cost.
 *
 * <p>Run: {@code nix develop -c gradle :benchmark:mempoolContentionProfile -PmempoolSize=100000}.
 */
public final class MempoolContentionMain {

  private static final long HUGE_BYTES = 8L << 30;

  private MempoolContentionMain() {}

  public static void main(String[] args) throws Exception {
    int size = 100_000;
    int spare = 16_000; // enough distinct fresh txs for both phases, without inflating the LSM run
    long phaseMillis = 4_000;
    for (String a : args) {
      if (a.startsWith("--size=")) {
        size = Integer.parseInt(a.substring(7).trim());
      } else if (a.startsWith("--spare=")) {
        spare = Integer.parseInt(a.substring(8).trim());
      } else if (a.startsWith("--phase-millis=")) {
        phaseMillis = Long.parseLong(a.substring(15).trim());
      } else {
        throw new IllegalArgumentException("unknown arg: " + a);
      }
    }
    System.err.println("# building N=" + size + " mempool (+" + spare + " spare) …");
    try (MempoolBenchFixture.Fixture fx = MempoolBenchFixture.build(size, spare, HUGE_BYTES)) {
      Mempool mp = fx.mempool;
      // Pre-sign+encode all spare txs up front — Ed25519/CBOR is tx construction, not admit cost,
      // and
      // must stay out of the timed ingest region.
      System.err.println("# pre-building " + spare + " fresh txs …");
      byte[][] txs = new byte[spare][];
      for (int i = 0; i < spare; i++) {
        txs[i] = fx.spareTx(i);
      }
      System.out.println(
          "phase\tingest_p50_us\tingest_p99_us\tingest_max_us\tingest_mean_us\t"
              + "ingest_ops\tadopt_reval_passes");

      // Ingest uses the admit-FITS path (mempool grows) — the RCA §2.4 steady state (mempool
      // climbing 1 tx per admit). No tx-count cap, so no admit is ever an idempotent no-op; a
      // shared
      // cursor walks DISTINCT fresh txs across all phases so we never re-admit a held id.
      int[] cursor = {0};

      // BASELINE: ingest alone, adopt idle.
      Result base = run(mp, txs, cursor, phaseMillis, false);
      System.out.println(base.row("baseline"));

      // CONTENDED: ingest while a revalidate storm holds the monitor.
      Result cont = run(mp, txs, cursor, phaseMillis, true);
      System.out.println(cont.row("contended"));

      // Summary to stderr so the TSV stays clean.
      double p99Tax = cont.p99Us() / Math.max(1e-9, base.p99Us());
      System.err.printf(
          "# ingest p99 latency ×%.1f under adopt contention (%.1f→%.1f us)%n",
          p99Tax, base.p99Us(), cont.p99Us());
      System.err.printf(
          "# ingest p50 ×%.1f (%.1f→%.1f us); max %.1f→%.1f us%n",
          cont.p50Ns / Math.max(1e-9, (double) base.p50Ns),
          base.p50Ns / 1_000.0,
          cont.p50Ns / 1_000.0,
          base.maxNs / 1_000.0,
          cont.maxNs / 1_000.0);
      System.err.printf(
          "# adopt completed %d revalidate passes while ingest contended (vs %d ingest-free "
              + "reference over the same wall time) — adopt throughput drop %.0f%%%n",
          cont.adoptPasses,
          base.adoptPassesEquivalent,
          base.adoptPassesEquivalent == 0
              ? Double.NaN
              : 100.0 * (1.0 - (double) cont.adoptPasses / base.adoptPassesEquivalent));
      // Spare-pool exhaustion is now caught inside run() the moment it truncates a phase — before
      // that phase's (misleading) row is ever printed — so there is nothing left to check here.
    }
  }

  /**
   * One measurement phase; {@code storm} toggles the competing adopt-side revalidate loop.
   * Package-visible (not private) so {@code BenchSmokeTest} can drive the spare-exhaustion
   * behaviour deterministically, without depending on real wall-clock throughput.
   */
  static Result run(Mempool mp, byte[][] txs, int[] cursor, long phaseMillis, boolean storm)
      throws InterruptedException {
    AtomicBoolean stop = new AtomicBoolean(false);
    AtomicLong adoptPasses = new AtomicLong();
    CountDownLatch adoptStarted = new CountDownLatch(storm ? 1 : 0);

    Thread adopt = null;
    if (storm) {
      adopt =
          new Thread(
              () -> {
                adoptStarted.countDown();
                while (!stop.get()) {
                  mp.revalidate(); // O(mempool) under the monitor
                  adoptPasses.incrementAndGet();
                }
              },
              "adopt-revalidate");
      adopt.start();
      adoptStarted.await();
    }

    // Ingest loop on this thread: time each admit's wall latency.
    long[] samples = new long[1 << 20];
    int n = 0;
    long deadline = System.nanoTime() + phaseMillis * 1_000_000L;
    while (System.nanoTime() < deadline && cursor[0] < txs.length) {
      byte[] tx = txs[cursor[0]++];
      long t0 = System.nanoTime();
      mp.admit(tx);
      long dt = System.nanoTime() - t0;
      if (n < samples.length) {
        samples[n] = dt;
      }
      n++;
    }
    // The spare pool ran dry with phase time still on the clock: the phase was silently
    // truncated (possibly to zero ops), so its samples do not represent a full-duration
    // measurement. Detect this BEFORE returning — a caller that prints the Result has no way to
    // tell a truncated phase from a real one, and the sibling MempoolScalabilityMain's fixed-rep
    // phases would already have failed a preflight budget check for the same reason.
    boolean exhausted = cursor[0] >= txs.length && System.nanoTime() < deadline;
    stop.set(true);
    long passes = adoptPasses.get();
    if (adopt != null) {
      adopt.join();
    }
    require(
        !exhausted,
        "spare exhausted mid-\""
            + (storm ? "contended" : "baseline")
            + "\" phase after "
            + n
            + " ops — raise --spare (used "
            + cursor[0]
            + "/"
            + txs.length
            + ")");

    int count = Math.min(n, samples.length);
    long[] used = Arrays.copyOf(samples, count);
    Arrays.sort(used);
    Result r = new Result();
    r.ops = n;
    r.adoptPasses = passes;
    r.p50Ns = pct(used, 50);
    r.p99Ns = pct(used, 99);
    r.maxNs = count == 0 ? 0 : used[count - 1];
    long sum = 0;
    for (long s : used) {
      sum += s;
    }
    r.meanNs = count == 0 ? 0 : sum / count;
    // For the adopt-throughput comparison, the baseline "adopt passes it COULD have done" is
    // measured by a short ingest-free adopt micro-run so the contended drop is meaningful.
    if (!storm) {
      r.adoptPassesEquivalent = adoptReference(mp, phaseMillis);
    }
    return r;
  }

  /**
   * How many revalidate passes the adopt thread completes in {@code phaseMillis} with NO ingest.
   */
  private static long adoptReference(Mempool mp, long phaseMillis) {
    long passes = 0;
    long deadline = System.nanoTime() + phaseMillis * 1_000_000L;
    while (System.nanoTime() < deadline) {
      mp.revalidate();
      passes++;
    }
    return passes;
  }

  private static void require(boolean cond, String msg) {
    if (!cond) {
      throw new IllegalStateException(msg);
    }
  }

  private static long pct(long[] sortedAsc, int p) {
    if (sortedAsc.length == 0) {
      return 0;
    }
    int idx = (int) Math.ceil(p / 100.0 * sortedAsc.length) - 1;
    return sortedAsc[Math.max(0, Math.min(sortedAsc.length - 1, idx))];
  }

  /** Package-visible for the same reason as {@link #run}. */
  static final class Result {
    int ops;
    long adoptPasses;
    long adoptPassesEquivalent;
    long p50Ns;
    long p99Ns;
    long maxNs;
    long meanNs;

    double p99Us() {
      return p99Ns / 1_000.0;
    }

    String row(String phase) {
      return phase
          + "\t"
          + fmtUs(p50Ns)
          + "\t"
          + fmtUs(p99Ns)
          + "\t"
          + fmtUs(maxNs)
          + "\t"
          + fmtUs(meanNs)
          + "\t"
          + ops
          + "\t"
          + adoptPasses;
    }

    private static String fmtUs(long ns) {
      return String.format("%.2f", ns / 1_000.0);
    }
  }
}
