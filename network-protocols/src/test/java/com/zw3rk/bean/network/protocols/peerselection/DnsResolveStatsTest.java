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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.network.protocols.peerselection.DnsResolveStats.Snapshot;
import org.junit.jupiter.api.Test;

/**
 * TP-1: the latency/outcome accumulator. Buckets are log-scale lower edges (ms) {@code
 * 0,1,2,5,10,20,50,100,200,500,1000,2000,5000,10000,+inf}; percentiles are reported as the
 * <b>upper edge</b> of the bucket the rank lands in, so a known synthetic distribution pins the
 * exact reported value. Covers the happy multi-bucket path plus the negative/edge cases: an empty
 * histogram, sub-millisecond truncation, half-open boundaries, and the open-ended overflow bucket.
 */
final class DnsResolveStatsTest {

  private static long ms(long millis) {
    return millis * 1_000_000L; // record() takes nanos
  }

  @Test
  void percentilesLandInTheExpectedBuckets() {
    DnsResolveStats stats = new DnsResolveStats();
    // 90 lookups at 7 ms → bucket [5,10), upper edge 10; 10 at 700 ms → bucket [500,1000), edge 1000.
    for (int i = 0; i < 90; i++) {
      stats.record(ms(7), true);
    }
    for (int i = 0; i < 10; i++) {
      stats.record(ms(700), true);
    }
    Snapshot snap = stats.snapshot();

    assertEquals(10, snap.p50Millis(), "p50 of the 90% mass lands in the 7 ms bucket → edge 10");
    assertEquals(1000, snap.p99Millis(), "p99 crosses into the 700 ms bucket → edge 1000");
    assertEquals(1000, snap.p999Millis(), "p999 also in the 700 ms bucket → edge 1000");
    assertEquals(100, snap.total());
  }

  @Test
  void resolvedAndEmptyCountsAreTracked() {
    DnsResolveStats stats = new DnsResolveStats();
    stats.record(ms(3), true);
    stats.record(ms(3), true);
    stats.record(ms(3), true);
    stats.record(ms(3), false);
    stats.record(ms(3), false);
    Snapshot snap = stats.snapshot();

    assertEquals(5, snap.total());
    assertEquals(3, snap.resolved());
    assertEquals(2, snap.empty());
  }

  @Test
  void emptyHistogramReportsZeroes() {
    Snapshot snap = new DnsResolveStats().snapshot();

    assertEquals(0, snap.total());
    assertEquals(0, snap.resolved());
    assertEquals(0, snap.empty());
    assertEquals(0, snap.p50Millis(), "no data → percentile is 0, not the first bucket edge");
    assertEquals(0, snap.p99Millis());
    assertEquals(0, snap.p999Millis());
  }

  @Test
  void subMillisecondLatencyTruncatesIntoTheFirstBucket() {
    DnsResolveStats stats = new DnsResolveStats();
    stats.record(500_000L, true); // 0.5 ms → bucket [0,1), upper edge 1
    assertEquals(1, stats.snapshot().p50Millis());
  }

  @Test
  void bucketBoundariesAreHalfOpenLowerInclusive() {
    // 5 ms is the inclusive lower edge of [5,10) → upper edge 10, NOT the [2,5) edge 5.
    DnsResolveStats atEdge = new DnsResolveStats();
    atEdge.record(ms(5), true);
    assertEquals(10, atEdge.snapshot().p50Millis());

    // 4 ms is just below → bucket [2,5) → upper edge 5.
    DnsResolveStats belowEdge = new DnsResolveStats();
    belowEdge.record(ms(4), true);
    assertEquals(5, belowEdge.snapshot().p50Millis());
  }

  @Test
  void latencyAboveTheTopBucketGoesToInfinity() {
    DnsResolveStats stats = new DnsResolveStats();
    stats.record(ms(20_000), false); // 20 s ≥ 10 s top edge → overflow bucket [10000,+inf)
    Snapshot snap = stats.snapshot();

    assertEquals(DnsResolveStats.UNBOUNDED_MILLIS, snap.p50Millis(), "overflow → +inf percentile");
    assertEquals(DnsResolveStats.UNBOUNDED_MILLIS, snap.p99Millis());
    assertEquals(1, snap.total());
    assertEquals(1, snap.empty());
  }
}
