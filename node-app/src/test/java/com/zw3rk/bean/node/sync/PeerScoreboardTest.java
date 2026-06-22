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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * The turbo-sync peer scoreboard (turbo-p2p #1): an EWMA of per-peer <em>fetch throughput</em>
 * (bytes/s on delivered ranges) plus a failure count, used to rank peers so the work-stealing
 * scheduler prefers fast peers and the adaptive pool drops the slow tail. Distinct from the
 * peer-selection {@code PeerMetrics} (which scores churn quality for connection management).
 */
final class PeerScoreboardTest {

  /** A fetch of {@code mbPerSec} MB/s expressed as bytes-over-1s for {@link PeerScoreboard}. */
  private static void recordMBs(PeerScoreboard<String> sb, String peer, long mbPerSec) {
    sb.recordFetch(peer, mbPerSec * 1_000_000L, 1_000_000_000L);
  }

  @Test
  void ranksFasterPeersAhead() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "fast", 100);
    recordMBs(sb, "slow", 5);

    assertTrue(sb.score("fast") > sb.score("slow"), "the faster peer must score higher");
    assertEquals(List.of("fast", "slow"), sb.ranked(), "ranked best→worst");
    assertEquals(List.of("fast"), sb.fastest(1));
    assertEquals(List.of("slow"), sb.slowest(1));
    assertEquals(2, sb.size());
  }

  @Test
  void throughputIsAnEwmaBlendNotJustTheLastSample() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "p", 100); // first sample sets the baseline: 100 MB/s
    recordMBs(sb, "p", 200); // EWMA: 0.5*200 + 0.5*100 = 150 MB/s

    double tput = sb.stats("p").orElseThrow().throughputBytesPerSec();
    assertEquals(150_000_000.0, tput, 1_000.0, "alpha=0.5 blends old and new");
  }

  @Test
  void failuresPenalizeScoreAndRanking() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "clean", 50);
    recordMBs(sb, "flaky", 50);
    sb.recordFailure("flaky");
    sb.recordFailure("flaky");

    assertTrue(sb.score("clean") > sb.score("flaky"), "failures must lower the score");
    assertEquals(List.of("clean", "flaky"), sb.ranked());
    assertEquals(2, sb.stats("flaky").orElseThrow().failures());
  }

  @Test
  void unknownPeerScoresZeroAndHasNoStats() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    assertEquals(0.0, sb.score("nobody"));
    assertTrue(sb.stats("nobody").isEmpty());
  }

  // ---- latency scorecard --------------------------------------------------------------------

  private static final long MS = 1_000_000L; // nanos per millisecond

  @Test
  void latencyRanksUnfetchedPeersBelowAnyThroughputButAboveUnknown() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    recordMBs(sb, "delivered", 5); // a peer that actually delivered (even just 5 MB/s)
    sb.recordLatency("close", 20 * MS); // a peer we only have a connect RTT for

    assertTrue(
        sb.score("delivered") > sb.score("close"),
        "a peer that delivered bytes outranks a latency-only peer");
    assertTrue(sb.score("close") > sb.score("nobody"), "a measured-RTT peer outranks an unknown");
    assertEquals(0.0, sb.score("nobody"));
  }

  @Test
  void lowerLatencyScoresHigherAmongUnfetchedPeers() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    sb.recordLatency("near", 30 * MS); // ~Asia-local
    sb.recordLatency("far", 300 * MS); // ~Frankfurt from Korea

    assertTrue(sb.score("near") > sb.score("far"), "the lower-RTT relay is auditioned first");
    assertEquals(30.0 * MS, sb.latency("near").orElseThrow());
    assertEquals(300.0 * MS, sb.latency("far").orElseThrow());
    assertTrue(sb.latency("nobody").isEmpty());
  }

  @Test
  void latencyIsAnEwmaAndPreservedAcrossFetchAndFailure() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    sb.recordLatency("p", 100 * MS); // baseline
    sb.recordLatency("p", 300 * MS); // EWMA: 0.5*300 + 0.5*100 = 200ms
    assertEquals(200.0 * MS, sb.latency("p").orElseThrow(), 1_000.0);

    recordMBs(sb, "p", 10); // a throughput sample must not wipe the latency scorecard
    sb.recordFailure("p");
    assertEquals(
        200.0 * MS, sb.latency("p").orElseThrow(), 1_000.0, "latency survives fetch+failure");
    assertEquals(1, sb.stats("p").orElseThrow().samples());
  }

  @Test
  void nonPositiveLatencyIsIgnored() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    sb.recordLatency("p", 0L);
    sb.recordLatency("p", -5L);
    assertTrue(sb.latency("p").isEmpty());
    assertTrue(sb.stats("p").isEmpty());
  }

  @Test
  void invalidSamplesAreIgnoredNoNanOrInfinity() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    sb.recordFetch("p", 100_000_000L, 0L); // zero elapsed — must not divide by zero
    sb.recordFetch("p", -5L, 1_000_000_000L); // negative bytes — invalid
    assertTrue(sb.stats("p").isEmpty(), "no valid sample was recorded");
    assertEquals(0.0, sb.score("p"));
  }

  @Test
  void rankingsOnAnEmptyBoardAreEmpty() {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.5);
    assertTrue(sb.ranked().isEmpty());
    assertTrue(sb.fastest(3).isEmpty());
    assertTrue(sb.slowest(3).isEmpty());
    assertEquals(0, sb.size());
  }

  @Test
  void concurrentUpdatesLoseNothing() throws Exception {
    PeerScoreboard<String> sb = new PeerScoreboard<>(0.3);
    int threads = 8;
    int perThread = 2000;
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(threads);
    for (int t = 0; t < threads; t++) {
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  start.await();
                  for (int i = 0; i < perThread; i++) {
                    sb.recordFetch("p", 10_000_000L, 1_000_000_000L);
                    sb.recordFailure("p");
                  }
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                } finally {
                  done.countDown();
                }
              });
    }
    start.countDown();
    assertTrue(done.await(30, TimeUnit.SECONDS), "workers finished");
    PeerScoreboard.Stats s = sb.stats("p").orElseThrow();
    assertEquals((long) threads * perThread, s.samples(), "no lost fetch updates");
    assertEquals((long) threads * perThread, s.failures(), "no lost failure updates");
    assertFalse(Double.isNaN(s.throughputBytesPerSec()));
  }
}
