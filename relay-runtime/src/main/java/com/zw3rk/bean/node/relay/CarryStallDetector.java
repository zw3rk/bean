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
 * The carry-progress judgement behind the relay's producer-follow watchdog (#155). It answers one
 * question, given the followed window tip sampled over time: has the tip failed to advance for
 * longer than a deadline?
 *
 * <p><b>Why this exists.</b> The relay follows the producer's chain into a window over the
 * producer's {@code :400x} dial-in and fans that window out on {@code :300x}. Two liveness
 * backstops already guard that link: the {@code #90} keepalive prober (which closes the mux when
 * the producer stops answering — a TCP/app-<em>DEAD</em> backhaul) and a steady-state socket read
 * timeout. Both miss a distinct failure the field surfaced (#155): a backhaul that stays
 * keepalive-<em>ALIVE</em> while the followed chain <em>FREEZES</em> — the producer's ChainSync
 * serve stops advancing, or a half-open fly-proxy path trickles keepalives but no blocks. The
 * keepalive prober keeps succeeding (so it never reaps), and the socket read timeout never fires
 * either (keepalive traffic keeps the shared TCP socket busy, so its per-read idle timeout is
 * continually refreshed even though the ChainSync sub-stream is starved). Carry silently freezes
 * with both sides believing the link is healthy — recoverable only by a manual {@code fly machine
 * restart}. This detector is the missing <em>chain-progress</em> liveness signal that turns that
 * into an automatic teardown.
 *
 * <p><b>Semantics.</b> The first observation seeds the baseline (never an immediate reap). Every
 * observation whose tip is strictly higher than the highest seen so far resets the stall timer to
 * that instant; an equal-or-lower tip lets the timer run. {@link #stalled} returns {@code true}
 * once the elapsed time since the last advance exceeds the deadline. A generous deadline is
 * intended: a false teardown on a genuinely quiet chain only costs a cheap reconnect that
 * re-anchors to the same tip, whereas a missed stall costs unbounded carry loss.
 *
 * <p><b>Thread-safety.</b> A single watchdog thread owns one instance and calls {@link #stalled}
 * serially, so the mutable state needs no synchronisation — a documented, confined mutable value
 * (never static). Pure judgement with an injected clock, so it is unit-testable without threads.
 */
final class CarryStallDetector {

  private final long stallDeadlineNanos;

  /**
   * Highest tip block number observed so far; {@link Long#MIN_VALUE} until the first observation.
   */
  private long highestTipBlockNo = Long.MIN_VALUE;

  /** The instant the tip last advanced (or the construction instant, before any advance). */
  private long lastAdvanceNanos;

  /**
   * @param stallDeadlineNanos how long the followed tip may stay frozen before it is a stall (must
   *     be positive)
   * @param nowNanos the construction instant (a monotonic {@link System#nanoTime} reading in
   *     production; a scripted value in tests)
   */
  CarryStallDetector(long stallDeadlineNanos, long nowNanos) {
    if (stallDeadlineNanos <= 0) {
      throw new IllegalArgumentException("stall deadline must be positive: " + stallDeadlineNanos);
    }
    this.stallDeadlineNanos = stallDeadlineNanos;
    this.lastAdvanceNanos = nowNanos;
  }

  /**
   * Observe the current followed tip block number at {@code nowNanos}. Returns {@code true} iff the
   * tip has not advanced for longer than the deadline — the signal to tear the stalled follow down.
   * An advancing tip resets the timer and returns {@code false}.
   */
  boolean stalled(long tipBlockNo, long nowNanos) {
    if (tipBlockNo > highestTipBlockNo) {
      highestTipBlockNo = tipBlockNo;
      lastAdvanceNanos = nowNanos;
      return false;
    }
    return nowNanos - lastAdvanceNanos > stallDeadlineNanos;
  }
}
