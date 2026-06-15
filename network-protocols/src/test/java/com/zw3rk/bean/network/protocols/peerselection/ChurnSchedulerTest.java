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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Deterministic (fake-clock) tests for the timed churn cadence. */
final class ChurnSchedulerTest {

  @Test
  void reducesOnIntervalThenRestoresAfterWindow() {
    PeerSelectionTargets base = PeerSelectionTargets.defaultDeadline();
    long[] now = {0};
    List<PeerSelectionTargets> applied = new ArrayList<>();
    ChurnScheduler churn =
        new ChurnScheduler(
            base,
            Duration.ofNanos(1000),
            Duration.ofNanos(100),
            () -> 0, // no fuzz
            applied::add,
            () -> now[0]);

    now[0] = 500;
    assertFalse(churn.poll(), "before the interval: no transition");
    assertTrue(applied.isEmpty());

    now[0] = 1000;
    assertTrue(churn.poll(), "at the interval edge: reduce");
    assertEquals(Churn.reduce(base), applied.get(applied.size() - 1));

    now[0] = 1050;
    assertFalse(churn.poll(), "within the reduce window: hold");

    now[0] = 1100;
    assertTrue(churn.poll(), "after the reduce window: restore");
    assertEquals(base, applied.get(applied.size() - 1));

    assertEquals(List.of(Churn.reduce(base), base), applied, "one reduce then one restore");

    // The next reduce is another interval away (1100 + 1000), not before.
    now[0] = 2000;
    assertFalse(churn.poll());
    now[0] = 2100;
    assertTrue(churn.poll());
    assertEquals(Churn.reduce(base), applied.get(applied.size() - 1), "the cadence repeats");
  }

  @Test
  void fuzzDelaysTheNextInterval() {
    PeerSelectionTargets base = PeerSelectionTargets.defaultDeadline();
    long[] now = {0};
    List<PeerSelectionTargets> applied = new ArrayList<>();
    // Constant 250 ns fuzz added to each base-phase interval.
    ChurnScheduler churn =
        new ChurnScheduler(
            base,
            Duration.ofNanos(1000),
            Duration.ofNanos(100),
            () -> 250,
            applied::add,
            () -> now[0]);

    now[0] = 1000;
    assertFalse(churn.poll(), "first reduce is at interval + fuzz = 1250, not 1000");
    now[0] = 1250;
    assertTrue(churn.poll());
    assertEquals(Churn.reduce(base), applied.get(0));
  }
}
