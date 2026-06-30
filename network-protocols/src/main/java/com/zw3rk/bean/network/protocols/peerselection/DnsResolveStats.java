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
package com.zw3rk.bean.network.protocols.peerselection;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * TP-1: a thread-safe, lock-light accumulator of per-lookup DNS resolution latency and outcome.
 * Each {@link #record(long, boolean)} drops the lookup's elapsed time into a fixed log-scale
 * histogram (one {@link AtomicLongArray} bump) and bumps a resolved/empty counter, so the
 * governor's resolver can be wrapped (see {@link InstrumentedDnsResolver}) and periodically
 * emit p50/p99/p999 latency + the resolved/empty split without any I/O or logging here.
 *
 * <p>The histogram is bounded and pre-sized — there is no per-lookup allocation and no lock — so
 * recording on the hot resolution path is cheap and contention-free across the virtual threads
 * that resolve relays concurrently. {@link #snapshot()} is a best-effort point-in-time read: under
 * concurrent recording the buckets and counters may be momentarily inconsistent by the handful of
 * in-flight records, which is acceptable for telemetry.
 *
 * <p>Percentiles are estimated from the histogram by reporting the <b>upper edge</b> of the bucket
 * the rank falls into — the conventional conservative quantile ("99% of lookups completed within X
 * ms"). A latency that exceeds the top finite edge (10 s) lands in the overflow bucket and its
 * percentile is reported as {@link #UNBOUNDED_MILLIS}.
 */
public final class DnsResolveStats {

  /**
   * Lower edges (inclusive) of the latency buckets, in milliseconds. Bucket {@code i} covers
   * {@code [edge[i], edge[i+1])}; the final bucket is the open-ended overflow {@code [10000, +inf)}.
   * Log-scale (1-2-5 decades) so the resolution is fine where lookups usually land (single-digit
   * ms) and coarse out in the timeout tail.
   */
  private static final long[] BUCKET_EDGES_MS = {
    0, 1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000
  };

  private static final int BUCKET_COUNT = BUCKET_EDGES_MS.length; // 14 (13 finite + 1 overflow)

  /**
   * The percentile reported when the rank falls in the open-ended overflow bucket — i.e. the
   * latency exceeded the top finite edge (10 s). Consumers should read this as "&gt; 10000 ms".
   */
  public static final long UNBOUNDED_MILLIS = Long.MAX_VALUE;

  /** Per-bucket lookup counts; every {@link #record} bumps exactly one entry. */
  private final AtomicLongArray buckets = new AtomicLongArray(BUCKET_COUNT);

  /** Lookups that resolved to ≥1 address. */
  private final AtomicLong resolvedCount = new AtomicLong();

  /** Lookups that resolved to no address (dead/slow/timed-out relay). */
  private final AtomicLong emptyCount = new AtomicLong();

  /** A point-in-time view of the accumulated latency percentiles (ms) and outcome counts. */
  public record Snapshot(
      long p50Millis, long p99Millis, long p999Millis, long total, long resolved, long empty) {}

  /**
   * Record one completed lookup.
   *
   * @param nanos the elapsed wall time of the lookup (from {@link System#nanoTime()} deltas);
   *     non-positive values are treated as 0
   * @param resolved {@code true} if the lookup yielded at least one address, {@code false} if empty
   */
  public void record(long nanos, boolean resolved) {
    long millis = nanos <= 0 ? 0 : nanos / 1_000_000L;
    buckets.incrementAndGet(bucketIndex(millis));
    if (resolved) {
      resolvedCount.incrementAndGet();
    } else {
      emptyCount.incrementAndGet();
    }
  }

  /** A best-effort snapshot of the percentiles and counts accumulated so far. */
  public Snapshot snapshot() {
    long[] local = new long[BUCKET_COUNT];
    long histTotal = 0;
    for (int i = 0; i < BUCKET_COUNT; i++) {
      local[i] = buckets.get(i);
      histTotal += local[i];
    }
    long resolved = resolvedCount.get();
    long empty = emptyCount.get();
    return new Snapshot(
        percentile(local, histTotal, 0.50),
        percentile(local, histTotal, 0.99),
        percentile(local, histTotal, 0.999),
        resolved + empty,
        resolved,
        empty);
  }

  /** The half-open log-scale bucket index for {@code millis} (always in {@code [0, BUCKET_COUNT)}). */
  private static int bucketIndex(long millis) {
    // Scan from the top so the common single-digit-ms case still terminates correctly; the [0,1)
    // bucket (index 0) is the floor since BUCKET_EDGES_MS[0] == 0 and millis ≥ 0.
    for (int i = BUCKET_COUNT - 1; i >= 1; i--) {
      if (millis >= BUCKET_EDGES_MS[i]) {
        return i;
      }
    }
    return 0;
  }

  /**
   * The conservative quantile estimate for {@code q}: the upper edge of the first bucket whose
   * cumulative count reaches the rank. Empty histogram → 0; the overflow bucket → {@link
   * #UNBOUNDED_MILLIS}.
   */
  private static long percentile(long[] local, long histTotal, double q) {
    if (histTotal == 0) {
      return 0;
    }
    long rank = (long) Math.ceil(q * histTotal);
    if (rank < 1) {
      rank = 1;
    } else if (rank > histTotal) {
      rank = histTotal;
    }
    long cumulative = 0;
    for (int i = 0; i < BUCKET_COUNT; i++) {
      cumulative += local[i];
      if (cumulative >= rank) {
        return bucketUpperEdge(i);
      }
    }
    return UNBOUNDED_MILLIS; // unreachable while rank ≤ histTotal; defensive
  }

  /** The exclusive upper edge (ms) of bucket {@code i}; the overflow bucket is {@link #UNBOUNDED_MILLIS}. */
  private static long bucketUpperEdge(int i) {
    return i + 1 < BUCKET_COUNT ? BUCKET_EDGES_MS[i + 1] : UNBOUNDED_MILLIS;
  }
}
