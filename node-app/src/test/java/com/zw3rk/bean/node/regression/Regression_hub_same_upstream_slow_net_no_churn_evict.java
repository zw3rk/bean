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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.p2p.PeerHealth;
import com.zw3rk.bean.node.p2p.PeerHealthMonitor;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression — the residual ~1–5 block tip lag on the hub-and-spoke magic-164/leios net (the
 * follow-on to #110). After #110 the multi-peer follow ADVANCES, but it still trailed the tip by a
 * few blocks with repeated {@code [multipeer] fast-evict N slow/silent peer(s) (behind the field)}
 * churn.
 *
 * <p><b>RCA.</b> {@link PeerHealth} gated {@code EVICT_LAGGING} on a <em>wall-clock</em> staleness
 * — {@code now - lastAdvance >= lagGrace} (8&nbsp;s) — calibrated for a fast net (1&nbsp;s blocks).
 * On the slow-cadence leios net (blocks many seconds apart) served by a single hub-and-spoke
 * upstream (all peers are DNS A-records of {@code leios-node.play.dev.cardano.org} — the SAME
 * chain), the whole field pauses between blocks and the hub streams in staggered bursts, so a lane
 * a few blocks behind that is KEEPING PACE with the field trips the 8&nbsp;s wall-clock grace and
 * is evicted — pointless churn, because every lane is the same upstream. Each such eviction
 * discards that peer's {@code CandidateFragment} (its validated headers ahead of our tip) and
 * forces a re-intersect + settled-chain fast-forward from our ADOPTED tip on reconnect ({@code
 * recentCheckpoints}), so no peer ever accumulates a fragment reaching the true tip → bean trails
 * 1–5 blocks and cannot forge on the exact tip.
 *
 * <p><b>Fix.</b> Measure the lag grace against the FIELD's own last advance, not wall-clock: a peer
 * that advanced within the grace of when the field last advanced is keeping pace and is not
 * evicted. This is provably {@code <=} the old staleness (field advance {@code <=} now), so it can
 * only REDUCE eviction, never add a false one, and is byte-identical on a fast net where the field
 * advances ~every tick.
 *
 * <p>This drives the real {@link PeerHealthMonitor} over a slow-cadence hub scenario and asserts NO
 * eviction across the whole run. Against the pre-fix wall-clock gate it FAILS: the phase-lagging
 * lanes are evicted at t=16&nbsp;s / 28&nbsp;s / 40&nbsp;s (the {@code fast-evict} churn). It does
 * NOT weaken genuine slow-peer eviction — a lane that stops advancing while the field climbs is
 * still evicted ({@code Regression_slow_peer_keeps_follow_behind}, {@code PeerHealthMonitorTest}).
 */
final class Regression_hub_same_upstream_slow_net_no_churn_evict {

  // Mirrors MultiPeerFollower.HEALTH_THRESHOLDS (3 blocks / 8 s grace / 30 s silent / keep 4) and
  // its HEALTH_TICK_MILLIS (4 s).
  private static final PeerHealth.Thresholds T = new PeerHealth.Thresholds(3, 8_000, 30_000, 4);
  private static final long TICK_MILLIS = 4_000;
  private static final String[] LANES = {"a", "b", "c", "d", "e", "f"};

  /**
   * The single hub streams a burst of +3 blocks every 12 s; the six lanes are the SAME chain but
   * phase-staggered — the fast lanes (a,b,c) receive each burst 8 s before the slow lanes (d,e,f).
   * Both groups advance every 12 s, so every lane KEEPS PACE with the (bursty) field; none is a
   * genuinely slow source. Between bursts the slow lanes sit up to 3 blocks behind the fast ones.
   */
  private static Map<String, Long> tipsAt(long t) {
    long fast = 103 + 3 * (t / 12_000); // advances at 12 s, 24 s, …
    long slow =
        100 + 3 * ((t + 4_000) / 12_000); // the same burst, 8 s later: advances at 8 s, 20 s…
    Map<String, Long> m = new HashMap<>();
    m.put("a", fast);
    m.put("b", fast);
    m.put("c", fast);
    m.put("d", slow);
    m.put("e", slow);
    m.put("f", slow);
    return m;
  }

  @Test
  void aSingleUpstreamHubWhoseLanesKeepPaceIsNeverChurnEvicted() {
    PeerHealthMonitor monitor = new PeerHealthMonitor(T, /* cooldown */ 60_000);
    Set<String> followed = Set.of(LANES);

    // Four bursts' worth of ticks (0 … 48 s). Pre-fix, the wall-clock grace evicts the
    // phase-lagging
    // slow lanes at t=16 s / 28 s / 40 s; post-fix (field-relative grace) every tick is quiet.
    for (long t = 0; t <= 48_000; t += TICK_MILLIS) {
      Set<String> evicted = monitor.tick(tipsAt(t), followed, t);
      assertTrue(
          evicted.isEmpty(),
          "no churn-eviction on a same-upstream hub whose lanes keep pace with the field — but at"
              + " t="
              + t
              + " ms evicted "
              + evicted);
    }
  }
}
