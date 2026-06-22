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

import com.zw3rk.bean.node.p2p.PeerHealth.Thresholds;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The stateful monitor that derives per-peer advance-time by diffing successive {@code
 * candidateTips()} snapshots, classifies via {@link PeerHealth}, and holds an eviction cool-down so
 * a just-dropped peer is not immediately re-dialed.
 */
final class PeerHealthMonitorTest {

  private static final Thresholds T = new Thresholds(3, 8_000, 30_000, 4);
  private static final long COOLDOWN = 60_000;

  private static Map<String, Long> tips(Object... kv) {
    var m = new java.util.HashMap<String, Long>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], ((Number) kv[i + 1]).longValue());
    }
    return m;
  }

  private static final Set<String> FOLLOWED = Set.of("a", "b", "c", "d", "e", "slow");

  @Test
  void aPeerKeepingUpIsNeverEvicted() {
    var m = new PeerHealthMonitor(T, COOLDOWN);
    long now = 0;
    for (int i = 0; i < 20; i++) {
      long h = 100 + i; // everyone advances together
      var ev = m.tick(tips("a", h, "b", h, "c", h, "d", h, "e", h, "slow", h), FOLLOWED, now);
      assertTrue(ev.isEmpty(), "no eviction while all keep up (tick " + i + ")");
      now += 4_000;
    }
  }

  @Test
  void aPeerThatStopsAdvancingWhileOthersDoIsEvictedAfterGrace() {
    var m = new PeerHealthMonitor(T, COOLDOWN);
    long now = 0;
    // warm up: all at 100
    m.tick(tips("a", 100, "b", 100, "c", 100, "d", 100, "e", 100, "slow", 100), FOLLOWED, now);
    // now 'slow' freezes at 100 while the rest climb; not evicted until >= grace AND >= lagBlocks
    Set<String> ev = Set.of();
    for (int i = 1; i <= 4; i++) {
      now += 4_000; // 4s, 8s, 12s, 16s
      long h = 100 + i; // others reach 101,102,103,104 → slow falls 1,2,3,4 behind
      ev = m.tick(tips("a", h, "b", h, "c", h, "d", h, "e", h, "slow", 100), FOLLOWED, now);
    }
    // by now slow is 4 behind (>=3) and frozen for 16s (>=8s grace)
    assertEquals(Set.of("slow"), ev);
    assertTrue(m.coolingDown("slow", now), "evicted peer enters cool-down");
    assertFalse(m.coolingDown("slow", now + COOLDOWN + 1), "cool-down expires");
    assertFalse(m.coolingDown("a", now), "a healthy peer is not cooling down");
  }

  @Test
  void aPeerThatFallsBehindThenCatchesUpIsNotEvicted() {
    var m = new PeerHealthMonitor(T, COOLDOWN);
    long now = 0;
    m.tick(tips("a", 100, "b", 100, "c", 100, "d", 100, "e", 100, "slow", 100), FOLLOWED, now);
    now += 8_000;
    m.tick(tips("a", 105, "b", 105, "c", 105, "d", 105, "e", 105, "slow", 100), FOLLOWED, now);
    now += 4_000;
    // slow catches up to the head before the lag persists past grace
    var ev =
        m.tick(tips("a", 106, "b", 106, "c", 106, "d", 106, "e", 106, "slow", 106), FOLLOWED, now);
    assertTrue(ev.isEmpty(), "a peer that caught up is not evicted");
  }

  @Test
  void stateForUnfollowedPeersIsForgotten() {
    var m = new PeerHealthMonitor(T, COOLDOWN);
    m.tick(tips("a", 100, "b", 100, "c", 100, "d", 100, "e", 100, "slow", 100), FOLLOWED, 0);
    // 'slow' drops out of the followed set; re-adding it later must start fresh (no stale lag)
    var smaller = Set.of("a", "b", "c", "d", "e");
    var ev = m.tick(tips("a", 110, "b", 110, "c", 110, "d", 110, "e", 110), smaller, 100_000);
    assertTrue(ev.isEmpty());
    assertFalse(m.tracks("slow"), "unfollowed peer's state is dropped");
  }
}
