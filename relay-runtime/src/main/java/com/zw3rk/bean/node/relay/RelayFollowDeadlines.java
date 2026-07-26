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
package com.zw3rk.bean.node.relay;

/**
 * RELAY-6: per-network scaling of the relay's follow-stall teardown deadlines.
 *
 * <p>A chain-progress guard (the swarm's {@link SwarmFollowStallGuard} and the ingress {@code
 * CarryStallDetector} watchdog) tears a followed link down once its observed tip stays frozen past
 * a deadline. For that to reap only genuine stalls and never a healthy-but-quiet link, the deadline
 * must sit <b>generously above the network's real inter-block gap</b>. A guard fires only on a
 * <em>frozen</em> follow — every roll-forward resets its timer — so the deadline's length matters
 * exclusively during a quiet-or-stalled stretch: if it is shorter than a routine gap, that routine
 * gap is misread as a stall and the link is torn down and re-dialed on <em>every</em> gap — pure
 * steady-state churn that discards each connection's gossip/follow freshness for nothing.
 *
 * <p><b>Fast Praos chains</b> (mainnet/preview/preprod, ~20 s active-slot cadence) keep the
 * caller's base deadline unchanged — a ~90–180 s deadline is already many block-intervals above
 * their gap.
 *
 * <p><b>The Leios / Musashi testnet</b> (magic {@value #LEIOS_NETWORK_MAGIC}) is a sparse
 * minority-forger net with ~100–600 s inter-block gaps, so a fixed ~90–180 s deadline fires on
 * essentially every routine quiet stretch. For it the deadline is lifted to at least {@link
 * #LEIOS_MIN_FOLLOW_STALL_DEADLINE_MILLIS}, generously above the ~600 s worst observed gap.
 *
 * <p><b>On the SW-1L / gossip-TTL ordering.</b> On a fast chain the swarm follow-stall deadline
 * sits below the fleet-max gossip TTL so a keepalive-masked stall reconnects (re-observing the tip)
 * before the fleet-max reference can lapse. On leios that ordering cannot hold — the gossip TTL is
 * already below the block gap, so a genuinely quiet chain lets the reference lapse regardless — and
 * that is harmless: a quiet chain has no leader ahead to re-anchor to, and the instant any sibling
 * <em>does</em> advance, its gossip is fresh and the follow-stall timer resets on the observed
 * roll-forward. The teardown deadline therefore governs only the wasteful churn, which lifting it
 * cures without weakening real-stall recovery (an advancing follow is never at the deadline).
 *
 * <p>Pure, side-effect-free, static: a network magic in, a scaled millis out. No state.
 */
final class RelayFollowDeadlines {

  /** The Leios / Musashi testnet network magic (the sparse-cadence net that needs scaling). */
  static final long LEIOS_NETWORK_MAGIC = 164L;

  /**
   * The minimum follow-stall deadline on leios: 15 min, ~1.5× the ~600 s worst observed inter-block
   * gap. Generous enough that a routine quiet stretch is never a false teardown, still far below
   * any manual-restart-only outage a genuine stall would otherwise cause.
   */
  static final long LEIOS_MIN_FOLLOW_STALL_DEADLINE_MILLIS = 900_000L;

  private RelayFollowDeadlines() {}

  /**
   * The follow-stall teardown deadline (millis) for {@code networkMagic}, given the fast-chain
   * {@code baseMillis} the caller would otherwise use. Fast nets return {@code baseMillis}
   * unchanged; leios returns at least {@link #LEIOS_MIN_FOLLOW_STALL_DEADLINE_MILLIS} (never below
   * the caller's base, so a caller with an already-generous base keeps it).
   */
  static long followStallDeadlineMillis(long networkMagic, long baseMillis) {
    if (networkMagic == LEIOS_NETWORK_MAGIC) {
      return Math.max(baseMillis, LEIOS_MIN_FOLLOW_STALL_DEADLINE_MILLIS);
    }
    return baseMillis;
  }
}
