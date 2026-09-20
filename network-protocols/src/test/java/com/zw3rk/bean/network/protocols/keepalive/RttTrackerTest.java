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
package com.zw3rk.bean.network.protocols.keepalive;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Per-peer EWMA of KeepAlive RTT: seeding, the smoothing recurrence, isolation, thread-safety. */
final class RttTrackerTest {

  @Test
  void unknownPeerHasNoReading() {
    RttTracker tracker = new RttTracker(0.5);
    assertEquals(Optional.empty(), tracker.smoothed("1.2.3.4:3001"));
    assertEquals(Optional.empty(), tracker.last("1.2.3.4:3001"));
  }

  @Test
  void firstSampleSeedsBothLastAndSmoothed() {
    RttTracker tracker = new RttTracker(0.5);
    tracker.record("peer", Duration.ofMillis(40));
    assertEquals(Optional.of(Duration.ofMillis(40)), tracker.last("peer"));
    // With no history, the EWMA seeds to the first sample exactly (not 0.5 * 40).
    assertEquals(Optional.of(Duration.ofMillis(40)), tracker.smoothed("peer"));
  }

  @Test
  void smoothedFollowsTheEwmaRecurrence() {
    // alpha = 0.25: smoothed' = 0.25*sample + 0.75*smoothed.
    RttTracker tracker = new RttTracker(0.25);
    tracker.record("peer", Duration.ofMillis(100)); // seed -> 100
    tracker.record("peer", Duration.ofMillis(200)); // 0.25*200 + 0.75*100 = 125
    assertEquals(Optional.of(Duration.ofMillis(200)), tracker.last("peer"), "last = latest sample");
    assertEquals(
        Optional.of(Duration.ofMillis(125)), tracker.smoothed("peer"), "EWMA after one update");
    tracker.record("peer", Duration.ofMillis(125)); // 0.25*125 + 0.75*125 = 125 (steady)
    assertEquals(Optional.of(Duration.ofMillis(125)), tracker.smoothed("peer"), "EWMA stays put");
  }

  @Test
  void peersAreTrackedIndependently() {
    RttTracker tracker = new RttTracker(0.5);
    tracker.record("a", Duration.ofMillis(10));
    tracker.record("b", Duration.ofMillis(90));
    assertEquals(Optional.of(Duration.ofMillis(10)), tracker.smoothed("a"));
    assertEquals(Optional.of(Duration.ofMillis(90)), tracker.smoothed("b"));
  }

  @Test
  void rejectsAlphaOutOfRange() {
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> new RttTracker(0.0));
    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalArgumentException.class, () -> new RttTracker(1.5));
  }

  @Test
  @Timeout(15)
  void concurrentRecordsAreThreadSafe() throws InterruptedException {
    RttTracker tracker = new RttTracker(0.5);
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
                    // Distinct keys per thread + a shared key: exercises both map growth and
                    // concurrent updates of one peer's EWMA without a torn/NPE state.
                    tracker.record("shared", Duration.ofMillis(20));
                    tracker.record("t-" + Thread.currentThread().threadId(), Duration.ofMillis(i));
                  }
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                } finally {
                  done.countDown();
                }
              });
    }
    start.countDown();
    assertTrue(done.await(10, TimeUnit.SECONDS), "all updater threads finished");
    // The shared peer received only 20ms samples, so its EWMA must be exactly 20ms (no torn math).
    assertEquals(Optional.of(Duration.ofMillis(20)), tracker.smoothed("shared"));
    assertFalse(tracker.smoothed("shared").get().isNegative(), "no corrupted negative value");
  }

  @Test
  void smoothedAllIsEmptyWhenNoPeerHasBeenRecorded() {
    assertTrue(new RttTracker().smoothedAll().isEmpty());
  }

  @Test
  void smoothedAllCopiesBothLastAndSmoothedForEveryPeer() {
    RttTracker tracker = new RttTracker(0.25);
    tracker.record("a", Duration.ofMillis(100));
    tracker.record("a", Duration.ofMillis(200));
    tracker.record("b", Duration.ofMillis(40));
    var all = tracker.smoothedAll();
    assertEquals(2, all.size());
    assertEquals(Duration.ofMillis(200), all.get("a").last());
    assertEquals(Duration.ofMillis(125), all.get("a").smoothed());
    assertEquals(Duration.ofMillis(40), all.get("b").last());
    assertEquals(Duration.ofMillis(40), all.get("b").smoothed());
  }

  @Test
  void smoothedAllDoesNotRetainAForgottenPeer() {
    RttTracker tracker = new RttTracker();
    tracker.record("gone", Duration.ofMillis(10));
    tracker.forget("gone");
    assertTrue(tracker.smoothedAll().isEmpty());
  }
}
