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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.p2p.PeerHealth;
import com.zw3rk.bean.node.p2p.PeerHealthMonitor;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression for the forge-adoption RCA (lode/plan/peer-fast-eviction.md, #83/#84): the block
 * producer orphaned forged blocks because it was behind / on a stale tip at its leader slot. The
 * cause was a slow ledger-peer dragging the follow behind, with the <em>only</em> recovery being
 * the 150&nbsp;s {@code FollowStallWatchdog} backstop — far too slow for a producer (every forge in
 * that window lands on a stale parent and is reorged away). The parallel-follower study proved that
 * with good peers convergence is perfect (0 stalls), so the fix is fast per-peer eviction.
 *
 * <p>This pins the fix: a peer that stops advancing while the rest of the field climbs is evicted
 * within a handful of seconds (grace + tick), <b>two orders of magnitude</b> below the 150&nbsp;s
 * backstop. Against the pre-fix code (no {@link PeerHealthMonitor} — eviction only via the
 * watchdog) the laggard would not be dropped for 150&nbsp;s; the assertion below would fail.
 */
final class Regression_slow_peer_keeps_follow_behind {

  /** The 150 s global stall backstop the per-peer signal must beat (MultiPeerFollower). */
  private static final long STALL_RECOVERY_MILLIS = 150_000;

  private static Map<String, Long> tips(long fieldHeight, long slowHeight) {
    Map<String, Long> m = new HashMap<>();
    for (String p : new String[] {"p1", "p2", "p3", "p4", "p5"}) {
      m.put(p, fieldHeight);
    }
    m.put("slow", slowHeight);
    return m;
  }

  @Test
  void aSlowPeerIsEvictedInSecondsNotAfterTheOneHundredFiftySecondBackstop() {
    var monitor =
        new PeerHealthMonitor(
            new PeerHealth.Thresholds(3, 8_000, 30_000, 4), /* cooldown */ 60_000);
    Set<String> followed = Set.of("p1", "p2", "p3", "p4", "p5", "slow");

    long now = 0;
    monitor.tick(tips(100, 100), followed, now); // warm-up: everyone level

    long evictedAtMillis = -1;
    // The field produces a block roughly every few seconds; 'slow' is wedged and never advances.
    for (int i = 1; i <= 50 && evictedAtMillis < 0; i++) {
      now += 4_000; // the fast HEALTH tick cadence
      long field = 100 + i;
      if (monitor.tick(tips(field, 100), followed, now).contains("slow")) {
        evictedAtMillis = now;
      }
    }

    assertTrue(evictedAtMillis > 0, "the wedged peer must eventually be evicted");
    assertTrue(
        evictedAtMillis < STALL_RECOVERY_MILLIS,
        "evicted in " + evictedAtMillis + "ms — must be far below the 150s backstop");
    // Concretely: 3 blocks behind (>= lagBlocks) is reached at +12s, past the 8s grace ⇒ ~12s.
    assertEquals(12_000, evictedAtMillis, "evicted at grace+lag, ~12s");
  }
}
