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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The realtime-path latency accumulator ({@link LatencyStats}). */
final class LatencyStatsTest {

  @Test
  void aggregatesCountMinAvgMaxAndTheMaxSlot() {
    LatencyStats s = new LatencyStats();
    s.record("adopt", 100, 900);
    s.record("adopt", 300, 950); // the max, at slot 950
    s.record("adopt", 200, 920);
    String out = s.drainAndFormat();
    assertTrue(out.contains("adopt n=3"), out);
    assertTrue(out.contains("min=100"), out);
    assertTrue(out.contains("avg=200"), out); // (100+300+200)/3
    assertTrue(out.contains("max=300ms@950"), out);
  }

  @Test
  void clampsNegativeSamplesToZeroRatherThanSkewing() {
    LatencyStats s = new LatencyStats();
    s.record("serve", -50, 10); // clock skew: a serve "before" the slot start
    assertTrue(s.drainAndFormat().contains("serve n=1 min=0 avg=0 max=0ms@10"));
  }

  @Test
  void drainResetsTheWindow() {
    LatencyStats s = new LatencyStats();
    s.record("forge", 42, 1);
    assertTrue(s.drainAndFormat().contains("forge n=1"));
    assertEquals("", s.drainAndFormat(), "a drained window with no new samples is empty");
  }

  @Test
  void multipleMetricsAreAllReportedInStableOrder() {
    LatencyStats s = new LatencyStats();
    s.record("forge", 10, 1);
    s.record("adopt", 20, 2);
    s.record("forge", 30, 3);
    String out = s.drainAndFormat();
    assertTrue(out.contains("forge n=2"), out);
    assertTrue(out.contains("adopt n=1"), out);
    assertTrue(out.indexOf("forge") < out.indexOf("adopt"), "first-seen metric reported first");
  }

  @Test
  void lifetimeAccumulatesAcrossDrainsUnlikeTheWindow() {
    LatencyStats s = new LatencyStats();
    s.record("forge.kes", 10, 1);
    s.drainAndFormat(); // resets the 30s window, but lifetime must persist
    s.record("forge.kes", 20, 2);
    s.record("forge.kes", 30, 3);
    // The window now holds only the 2 post-drain samples...
    assertTrue(s.drainAndFormat().contains("forge.kes n=2"));
    // ...but lifetime holds all three: min=10, avg=20, max=30.
    String life = s.formatLifetime("forge");
    assertTrue(life.contains("forge.kes n=3"), life);
    assertTrue(life.contains("min=10"), life);
    assertTrue(life.contains("avg=20"), life);
    assertTrue(life.contains("max=30"), life);
  }

  @Test
  void lifetimePrefixFiltersAndIsEmptyBeforeAnySample() {
    LatencyStats s = new LatencyStats();
    assertEquals("", s.formatLifetime("forge"), "no samples yet ⇒ empty");
    s.record("forge.sigma", 25, 1);
    s.record("adopt", 5, 1); // a non-forge metric must not appear under the "forge" prefix
    String life = s.formatLifetime("forge");
    assertTrue(life.contains("forge.sigma n=1"), life);
    assertTrue(!life.contains("adopt"), life);
  }
}
