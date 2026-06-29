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
package com.zw3rk.bean.node.p2p;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;

/**
 * Per-peer quality tracker — real <b>upstreamyness</b> (first-to-deliver count, windowed by
 * blockNo) + <b>fetchyness</b> (block-fetch contribution), the cardano-node hot-peer ranking
 * (lode/research/networking/diffusion-reach-and-peer-selection.md §2b). Replaces the
 * freshness/RTT/recency proxy of {@link ShadowGovernor#metrics}.
 */
final class PeerQualityTrackerTest {

  // ---- upstreamyness: first-to-deliver owns the credit -----------------------

  @Test
  void firstDelivererGetsTheCreditLaterDeliverersGetNone() {
    var t = new PeerQualityTracker();
    t.recordHeaderArrival("a", 10L, 100L); // a is first (smallest arrival nanos)
    t.recordHeaderArrival("b", 10L, 200L); // b later → no credit
    t.recordHeaderArrival("c", 10L, 300L); // c later → no credit

    assertEquals(1.0, t.upstreamyness("a"));
    assertEquals(0.0, t.upstreamyness("b"));
    assertEquals(0.0, t.upstreamyness("c"));
    assertEquals(1.0, t.quality("a"));
    assertEquals(0.0, t.quality("b"));
  }

  @Test
  void anOutOfOrderEarlierArrivalReassignsTheCredit() {
    var t = new PeerQualityTracker();
    t.recordHeaderArrival("a", 10L, 200L); // a holds the credit (only deliverer so far)
    assertEquals(1.0, t.upstreamyness("a"));

    t.recordHeaderArrival("b", 10L, 100L); // earlier nanos for the SAME block → credit moves to b
    assertEquals(0.0, t.upstreamyness("a"));
    assertEquals(1.0, t.upstreamyness("b"));

    t.recordHeaderArrival("c", 10L, 300L); // later nanos → does NOT steal
    assertEquals(1.0, t.upstreamyness("b"));
    assertEquals(0.0, t.upstreamyness("c"));
  }

  @Test
  void aPeerEarnsOneCreditPerDistinctBlockItDeliversFirst() {
    var t = new PeerQualityTracker();
    t.recordHeaderArrival("a", 10L, 100L);
    t.recordHeaderArrival("a", 11L, 100L);
    t.recordHeaderArrival("a", 12L, 100L);
    t.recordHeaderArrival("b", 11L, 50L); // b beats a on block 11 only

    assertEquals(2.0, t.upstreamyness("a")); // blocks 10 + 12
    assertEquals(1.0, t.upstreamyness("b")); // block 11
  }

  // ---- fetchyness ------------------------------------------------------------

  @Test
  void moreFetchesMeanHigherFetchyness() {
    var t = new PeerQualityTracker();
    t.recordFetch("a", 5);
    t.recordFetch("a", 3);
    t.recordFetch("b", 2);

    assertEquals(8.0, t.fetchyness("a"));
    assertEquals(2.0, t.fetchyness("b"));
  }

  @Test
  void qualityIsUpstreamynessPlusFetchyness() {
    var t = new PeerQualityTracker();
    t.recordHeaderArrival("a", 10L, 100L);
    t.recordHeaderArrival("a", 11L, 100L); // upstreamyness 2
    t.recordFetch("a", 4); // fetchyness 4

    assertEquals(2.0, t.upstreamyness("a"));
    assertEquals(4.0, t.fetchyness("a"));
    assertEquals(6.0, t.quality("a"));
  }

  // ---- windowing -------------------------------------------------------------

  @Test
  void anOldBlocksCreditAgesOutOnceTheWindowSlidesPastIt() {
    var t = new PeerQualityTracker(3); // window = 3 most-recent blockNos
    t.recordHeaderArrival("a", 1L, 100L); // a credited for block 1
    t.recordHeaderArrival("b", 2L, 100L);
    t.recordHeaderArrival("c", 3L, 100L);
    assertEquals(1.0, t.upstreamyness("a"), "block 1 still in window");

    t.recordHeaderArrival("d", 4L, 100L); // 4th distinct block → block 1 evicted
    assertEquals(0.0, t.upstreamyness("a"), "block 1 aged out");
    assertEquals(1.0, t.upstreamyness("d"));
    assertEquals(1.0, t.upstreamyness("b"), "blocks 2,3,4 remain");
  }

  @Test
  void fetchContributionAgesOutWithTheBlockWindow() {
    var t = new PeerQualityTracker(2); // window = 2 blocks
    t.recordHeaderArrival("a", 1L, 100L); // creates block-1 bucket (the current frontier)
    t.recordFetch("a", 5); // attached to the block-1 bucket
    assertEquals(5.0, t.fetchyness("a"));

    t.recordHeaderArrival("b", 2L, 100L); // window now {1,2}
    t.recordHeaderArrival("c", 3L, 100L); // 3rd block → block-1 bucket evicts, its fetches age out
    assertEquals(0.0, t.fetchyness("a"));
  }

  // ---- unknown peer ----------------------------------------------------------

  @Test
  void anUnknownPeerScoresZero() {
    var t = new PeerQualityTracker();
    assertEquals(0.0, t.upstreamyness("ghost"));
    assertEquals(0.0, t.fetchyness("ghost"));
    assertEquals(0.0, t.quality("ghost"));
  }

  // ---- concurrency -----------------------------------------------------------

  /**
   * Many virtual threads record header arrivals for the same set of blocks concurrently, each with
   * a designated global-minimum-nanos winner. The tracker must, regardless of interleaving: (1)
   * credit exactly the min-nanos peer per block, and (2) conserve credit — the total across all
   * peers must equal the number of distinct blocks (no lost or double counting).
   */
  @Test
  void concurrentRecordsConserveCreditAndPickTheGlobalMinimum() throws Exception {
    int blocks = 2000;
    // Window large enough that nothing ages out, so total credit == blocks.
    var t = new PeerQualityTracker(blocks + 16);
    String winner = "p-winner"; // always the smallest arrival nanos for every block

    List<Callable<Void>> tasks = new ArrayList<>();
    var start = new CountDownLatch(1);
    for (long block = 0; block < blocks; block++) {
      final long b = block;
      // Four concurrent deliverers per block; the winner uses nanos 1, losers use larger nanos.
      for (int peer = 0; peer < 4; peer++) {
        final int p = peer;
        tasks.add(
            () -> {
              start.await();
              if (p == 0) {
                t.recordHeaderArrival(winner, b, 1L);
              } else {
                // random larger arrival nanos in random thread order
                long nanos = 100L + ThreadLocalRandom.current().nextLong(1_000L);
                t.recordHeaderArrival("loser-" + p, b, nanos);
              }
              return null;
            });
      }
    }

    try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<Void>> futures = new ArrayList<>();
      for (Callable<Void> task : tasks) {
        futures.add(pool.submit(task));
      }
      start.countDown(); // release all at once for maximum interleaving
      for (Future<Void> f : futures) {
        f.get();
      }
    }

    // (1) the global minimum (nanos 1) owns every block.
    assertEquals((double) blocks, t.upstreamyness(winner));
    // (2) credit is conserved: the losers hold none, so the total is exactly `blocks`.
    double total =
        t.upstreamyness(winner)
            + t.upstreamyness("loser-1")
            + t.upstreamyness("loser-2")
            + t.upstreamyness("loser-3");
    assertEquals((double) blocks, total);
  }

  /** A fetch stress: concurrent fetch records sum exactly (windowed, nothing aged out). */
  @Test
  void concurrentFetchesSumExactly() throws Exception {
    int rounds = 5000;
    var t = new PeerQualityTracker(rounds + 16);
    // Seed a frontier bucket so fetches attach to a block and the window is well-defined.
    t.recordHeaderArrival("seed", 0L, 1L);

    var start = new CountDownLatch(1);
    List<Callable<Void>> tasks = new ArrayList<>();
    for (int i = 0; i < rounds; i++) {
      tasks.add(
          () -> {
            start.await();
            t.recordFetch("f", 2);
            return null;
          });
    }
    try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<Void>> futures = new ArrayList<>();
      for (Callable<Void> task : tasks) {
        futures.add(pool.submit(task));
      }
      start.countDown();
      for (Future<Void> f : futures) {
        f.get();
      }
    }
    assertEquals((double) rounds * 2, t.fetchyness("f"));
  }
}
