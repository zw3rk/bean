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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.OptionalDouble;
import org.junit.jupiter.api.Test;

/**
 * Increment 1 of the tip-delivery-ranked selection (lode/plan/adoption-latency.md Part B): the
 * per-peer EWMA of <em>tip-delivery latency</em> — how far behind the FIRST peer to deliver each
 * new block height a peer hands us that height. The fastest deliverer of a height scores lag 0; a
 * chronically-slow-but-on-chain peer accrues a positive EWMA even while it never trips the coarse
 * 3-block/30-s health gates. Measure-only (Increment 1): no behaviour change, exposed read-only
 * like {@link com.zw3rk.bean.network.protocols.keepalive.RttTracker}.
 */
final class TipDeliveryTrackerTest {

  // A low sample floor + eager alpha so the deterministic assertions below are exact.
  private static Config cfg() {
    return new Config(1.0, 1); // alpha=1 (last sample wins), minSamples=1
  }

  private record Config(double alpha, int minSamples) {}

  private static TipDeliveryTracker tracker(Config c) {
    return new TipDeliveryTracker(c.alpha(), c.minSamples());
  }

  @Test
  void theFirstDelivererOfAHeightScoresZeroLag() {
    TipDeliveryTracker t = tracker(cfg());
    assertEquals(0L, t.record("fast", 100L, 1_000L), "first to deliver height 100 ⇒ lag 0");
    // a slower peer delivering the SAME height 800 ms later is 800 ms behind the field
    assertEquals(800L, t.record("slow", 100L, 1_800L));
  }

  @Test
  void theEwmaTracksAChronicallySlowPeer() {
    // alpha=1 so the smoothed value equals the latest lag exactly (deterministic).
    TipDeliveryTracker t = tracker(cfg());
    t.record("fast", 10L, 1_000L); // fastest — seeds first-seen(10)=1000
    t.record("slow", 10L, 2_000L); // 1000 ms behind
    t.record("fast", 11L, 3_000L); // fastest — first-seen(11)=3000
    t.record("slow", 11L, 4_500L); // 1500 ms behind
    assertEquals(OptionalDouble.of(0.0), t.smoothedMillis("fast"));
    assertEquals(OptionalDouble.of(1500.0), t.smoothedMillis("slow"));
  }

  @Test
  void anUnknownPeerHasNoReading() {
    assertTrue(tracker(cfg()).smoothedMillis("ghost").isEmpty());
  }

  @Test
  void aReadingIsWithheldUntilMinSamplesToDampNoise() {
    // Hysteresis: three samples required before the EWMA is reported (a one-off slow delivery must
    // not deprioritise a peer). With minSamples=3 the first two deliveries report nothing.
    TipDeliveryTracker t = new TipDeliveryTracker(0.5, 3);
    t.record("p", 1L, 100L);
    assertTrue(t.smoothedMillis("p").isEmpty(), "1 sample < minSamples");
    t.record("p", 2L, 200L);
    assertTrue(t.smoothedMillis("p").isEmpty(), "2 samples < minSamples");
    t.record("p", 3L, 300L);
    assertTrue(t.smoothedMillis("p").isPresent(), "3 samples ⇒ reported");
  }

  @Test
  void outOfOrderReDeliveryOfAHeightKeepsTheEarliestFirstSeen() {
    // A peer that re-delivers a height it already saw (a rollback re-buffer) must not corrupt the
    // shared first-seen — min wins, so the earliest arrival stays the reference.
    TipDeliveryTracker t = tracker(cfg());
    t.record("a", 5L, 5_000L); // first-seen(5)=5000
    // 'a' re-delivers height 5 at an EARLIER-looking now (should never lower first-seen below 5000)
    assertEquals(0L, t.record("a", 5L, 5_000L));
    // a genuinely later delivery is measured against the earliest, not the re-delivery
    assertEquals(200L, t.record("b", 5L, 5_200L));
  }

  @Test
  void forgetDropsAPeerReading() {
    TipDeliveryTracker t = tracker(cfg());
    t.record("p", 1L, 100L);
    assertTrue(t.smoothedMillis("p").isPresent());
    t.forget("p");
    assertFalse(t.smoothedMillis("p").isPresent());
  }

  @Test
  void heightWindowBoundsMemoryAndReSeedsFirstSeenForAncientHeights() {
    // The first-seen map is pruned to a recent window so a catch-up peer replaying long-settled
    // heights does not carry an ancient reference (which would inflate its lag by hours). A height
    // far below the window floor is re-seeded ⇒ that (re)delivery scores lag 0, not a huge value.
    TipDeliveryTracker t = new TipDeliveryTracker(1.0, 1, 4); // window = 4 heights
    for (long h = 1; h <= 10; h++) {
      t.record("ahead", h, 1_000L + h); // ahead peer walks the tip; low heights get pruned
    }
    // height 1 is far below the window floor (top height 10, window 4) ⇒ re-seeded, lag 0
    assertEquals(0L, t.record("catchup", 1L, 100_000L));
  }

  @Test
  void percentilesSummariseTheField() {
    TipDeliveryTracker t = tracker(cfg());
    // one fast peer (lag 0) and three increasingly-slow ones over the same heights
    t.record("fast", 1L, 1_000L);
    t.record("s1", 1L, 1_100L); // 100
    t.record("s2", 1L, 1_400L); // 400
    t.record("s3", 1L, 2_000L); // 1000
    TipDeliveryTracker.Percentiles p = t.percentiles();
    assertEquals(4, p.peers());
    assertTrue(p.p50Millis() >= 100.0 && p.p50Millis() <= 400.0, "p50 in the middle of the field");
    assertTrue(p.p95Millis() >= 400.0, "p95 near the slowest");
  }
}
