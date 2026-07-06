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

import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * SW-1L (task #175): a per-connection CHAIN-PROGRESS liveness guard for ONE swarm peer-follow — the
 * swarm-follow analogue of the ingress {@link CarryStallDetector} / {@code #155} carry-watchdog that
 * {@code RelayUpstreamListener} already runs on the producer feed.
 *
 * <p><b>Why the swarm follow needs its own backstop.</b> A swarm follow multiplexes ChainSync +
 * keepalive over ONE mux, whose only liveness backstop is the bearer socket read timeout ({@code
 * Mux.DEFAULT_READ_TIMEOUT_MILLIS}). Keepalive traffic continually refreshes that per-read idle
 * timeout, so a keepalive-<em>ALIVE</em> / ChainSync-<em>FROZEN</em> stall — the peer keeps
 * answering keepalives but stops delivering roll-forwards (a half-open fly-proxy path, or a stale
 * server-side ChainSync cursor after a redeploy) — parks the follow forever: its served window
 * freezes AND its tip-observer stops firing. That starves the SW-1 fleet-max gossip the follow
 * feeds, so after the gossip TTL the {@link SwarmBackhaulWatchdog} sees no leader and goes blind —
 * exactly when it is needed (the observed leios single-feed freeze, task #175). The bearer read
 * timeout is the wrong signal (keepalive masks it); this guard is the missing <em>chain-progress</em>
 * signal, mirroring what {@link CarryStallDetector} adds for the ingress.
 *
 * <p><b>What it does.</b> It samples the tip observed FROM this follow (the peer's advertised {@code
 * Tip}, stamped by the same {@code tipObserver} that feeds the gossip). If that tip has not advanced
 * within a generous deadline, it {@link Teardown#tearDown() tears the follow down} — production wires
 * this to interrupting the follow thread, which unblocks its wedged socket read so {@code
 * FollowSession.followOnce} returns and the swarm reconnects. A fresh connection is unaffected by the
 * wedge, so the reconnect BOTH catches the follower up AND re-establishes the fleet-max observation.
 *
 * <p><b>Extend-only / idempotent.</b> The recovery is a reconnect, which re-runs the ordinary
 * shared-window swarm follow (never a {@code rollbackTo(ORIGIN)} / window wipe — the #33 invariant),
 * and a false teardown on a genuinely quiet chain only costs a cheap re-anchor to the same tip —
 * exactly the {@link CarryStallDetector} tradeoff. The producer is untouched (ADR-0038 constraint 1:
 * it still knows only the one opaque anycast endpoint); this is entirely swarm-internal.
 *
 * <p><b>Thread-safety.</b> A single guard thread owns one instance and calls {@link #tickOnce}
 * serially, so its {@link CarryStallDetector} needs no synchronisation — a confined mutable value
 * with an injected clock (never static), unit-testable without threads via {@link #tickOnce}.
 */
final class SwarmFollowStallGuard {

  /**
   * The recovery action: tear the wedged follow down. Injected so the guard is unit-testable without
   * sockets/threads, and so production wires it to interrupting the follow thread (which unblocks
   * the mux read → {@code FollowSession.followOnce} returns → the swarm's reconnect loop re-dials).
   */
  @FunctionalInterface
  interface Teardown {
    void tearDown();
  }

  private final LongSupplier observedTipBlock;
  private final long pollMillis;
  private final Teardown teardown;
  private final BooleanSupplier running;
  private final LongSupplier nanoClock;
  private final CarryStallDetector stall;

  /**
   * @param observedTipBlock the latest tip block number observed FROM this follow ({@link
   *     Long#MIN_VALUE} until the first observation — a never-observed follow is treated as frozen so
   *     a connect-before-intersect wedge still reconnects)
   * @param stallDeadlineNanos how long the observed tip may stay frozen before the follow is torn
   *     down — set generously above the network's block interval + jitter yet below the gossip TTL so
   *     the fleet-max reference never fully lapses (a false teardown only costs a cheap re-anchor)
   * @param pollMillis how often the background loop samples
   * @param teardown the recovery action (interrupt the follow → reconnect)
   * @param running the swarm liveness gate (the loop exits when it goes false)
   * @param nanoClock monotonic clock (production {@link System#nanoTime}; a scripted value in tests)
   */
  SwarmFollowStallGuard(
      LongSupplier observedTipBlock,
      long stallDeadlineNanos,
      long pollMillis,
      Teardown teardown,
      BooleanSupplier running,
      LongSupplier nanoClock) {
    this.observedTipBlock = observedTipBlock;
    this.pollMillis = Math.max(1L, pollMillis);
    this.teardown = teardown;
    this.running = running;
    this.nanoClock = nanoClock;
    this.stall = new CarryStallDetector(stallDeadlineNanos, nanoClock.getAsLong());
  }

  /**
   * One deterministic poll at {@code nowNanos}: tear the follow down iff its observed tip has stayed
   * frozen past the deadline. Returns whether it tore down. Advances the internal {@link
   * CarryStallDetector} timer (it must observe every sample), so a background loop calls it once per
   * poll and a regression can step it without racing a thread.
   */
  boolean tickOnce(long nowNanos) {
    if (stall.stalled(observedTipBlock.getAsLong(), nowNanos)) {
      teardown.tearDown();
      return true;
    }
    return false;
  }

  /**
   * Begin the background chain-progress poll on a virtual thread until {@code running} goes false or
   * a stall is torn down (one-shot: once torn down, the follow ends and the swarm's reconnect loop
   * builds a fresh guard for the next attempt). Returns the guard thread so the caller can interrupt
   * it when the follow ends for any other reason.
   */
  Thread start() {
    return Thread.ofVirtual()
        .name("swarm-follow-stall-guard")
        .start(
            () -> {
              while (running.getAsBoolean()) {
                try {
                  Thread.sleep(pollMillis);
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  return;
                }
                if (!running.getAsBoolean()) {
                  return;
                }
                try {
                  if (tickOnce(nanoClock.getAsLong())) {
                    return; // torn down — the follow ends and reconnects with a fresh guard
                  }
                } catch (RuntimeException e) {
                  // A guard must never take the swarm down: log and keep sampling.
                  System.err.println("swarm follow stall guard poll failed, continuing: " + e);
                }
              }
            });
  }
}
