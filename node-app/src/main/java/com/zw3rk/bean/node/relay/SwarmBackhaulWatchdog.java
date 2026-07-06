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

import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * SW-1 (task #171): the swarm-side backhaul watchdog that stops a single-feed freeze from stranding
 * a non-fed region (ADR-0038 / {@code lode/plan/relay-swarm-bidirectional-rework.md} §3.2). It is
 * the swarm-distribution analogue of the {@code #90}/{@code #155} <em>ingress</em> self-recovery: a
 * fed machine's {@link RelayUpstreamListener} already carries a keepalive prober + a {@link
 * CarryStallDetector} carry-watchdog on the served window, but the swarm followers that
 * redistribute that feed had <b>no equivalent backstop</b> — so when the feed froze, {@code
 * sjc/iad/nrt} stranded ~1165 blocks behind the fed {@code fra}, all reporting {@code Δ=0} (current
 * relative to their frozen upstream), and never recovered.
 *
 * <p><b>Why {@code reanchorAhead} (#91) alone is not enough.</b> The extend-only swarm re-anchor
 * only fires when a sibling replies {@code IntersectNotFound} <em>and</em> advertises a strictly
 * higher tip. A laggard following a <em>frozen</em> sibling still intersects it (both at the same
 * stale block), so the follow returns {@code IntersectFound}, rolls forward zero blocks, and never
 * even considers a re-anchor — it is "caught up" to a dead upstream. Nothing on the laggard
 * <em>knows</em> it is stale, because the only progress signal ({@code slot − prevTipSlot}) is
 * relative, with no absolute-lag reference.
 *
 * <p><b>What this adds (SW-1a + SW-1b).</b>
 *
 * <ul>
 *   <li><b>SW-1a — absolute-lag staleness (wall clock + fleet-max).</b> A {@link
 *       CarryStallDetector} over the machine's <em>own</em> served-window tip supplies the
 *       wall-clock half (has the tip failed to advance for a generous deadline?), and {@link
 *       SwarmTipGossip#leadingTip} supplies the absolute half (is a sibling's tip more than a small
 *       margin ahead of mine?). Only when <em>both</em> hold is the machine {@code maybe-stale} —
 *       distinguishing "frozen 1165 behind" from "at the leading tip on a quiet chain." That pure
 *       judgement is {@link #stalledLeader}.
 *   <li><b>SW-1b — directed re-anchor to the leader.</b> When maybe-stale, the machine actively
 *       follows the sibling holding the fleet-max tip (the {@link SwarmTipGossip.Leader}) rather
 *       than waiting to <em>happen</em> to be following it and <em>happen</em> to hit {@code
 *       IntersectNotFound}. The re-anchor itself runs the ordinary shared-window follow against the
 *       leader ({@link DirectedReanchor}), which is <b>extend-only / idempotent</b> by
 *       construction: it advances the served window forward (a normal roll-forward, or the
 *       extend-only {@code reanchorAhead} when the leader's floor is above us) and <b>never</b>
 *       {@code rollbackTo(ORIGIN)}, so it cannot re-open the #33 fleet-wide wipe cascade nor thrash
 *       under reconnects.
 * </ul>
 *
 * <p>The producer is untouched — this is entirely swarm-internal; the producer still knows only the
 * one opaque anycast endpoint (ADR-0038 constraint 1).
 *
 * <p><b>Thread-safety.</b> A single watchdog virtual thread owns the {@link CarryStallDetector} and
 * calls {@link #stalledLeader} serially, so its state needs no synchronisation — a confined mutable
 * value with an injected clock (never static), unit-testable without threads via {@link #tickOnce}.
 */
final class SwarmBackhaulWatchdog {

  /**
   * The recovery action: follow the fleet-leader and catch the served window up. Injected so the
   * watchdog is unit-testable without sockets, and so production wires the real shared-window
   * follow ({@code FollowSession.followOnce} → {@code N2nFollowEngine}) that is extend-only by
   * construction.
   */
  @FunctionalInterface
  interface DirectedReanchor {
    void reanchorTo(SwarmTipGossip.Leader leader);
  }

  private final RelaySwarmWindow window;
  private final SwarmTipGossip gossip;
  private final long lagMarginBlocks;
  private final long pollIntervalMillis;
  private final DirectedReanchor reanchor;
  private final BooleanSupplier running;
  private final LongSupplier nanoClock;
  private final CarryStallDetector localStall;

  /**
   * A narrow view of the served window the watchdog needs (its current tip block number), so the
   * watchdog can be driven in a unit test without a full {@link WindowedChainReader}. The
   * production wiring passes {@code window::tip} composed to a block-number supplier.
   */
  @FunctionalInterface
  interface RelaySwarmWindow {
    long tipBlockNo();
  }

  /**
   * @param window the machine's own served window (its tip is the wall-clock freeze signal)
   * @param gossip the fleet-max leading-tip gossip (the absolute-lag reference)
   * @param lagMarginBlocks re-anchor only when the leader is more than this many blocks ahead (so a
   *     one/two-block momentary gap on a live chain is never a false teardown)
   * @param stallDeadlineNanos how long the served tip may stay frozen before it is a stall — set
   *     well above the network's block interval + jitter (a false teardown only costs a cheap
   *     extend-only re-anchor to the same-or-higher tip; a missed stall strands the region)
   * @param pollIntervalMillis how often the background loop samples
   * @param reanchor the recovery action (follow the leader; extend-only)
   * @param running the swarm liveness gate (the loop exits when it goes false)
   * @param nanoClock monotonic clock (production {@link System#nanoTime}; a scripted value in
   *     tests)
   */
  SwarmBackhaulWatchdog(
      RelaySwarmWindow window,
      SwarmTipGossip gossip,
      long lagMarginBlocks,
      long stallDeadlineNanos,
      long pollIntervalMillis,
      DirectedReanchor reanchor,
      BooleanSupplier running,
      LongSupplier nanoClock) {
    if (lagMarginBlocks < 0) {
      throw new IllegalArgumentException("lag margin must be >= 0: " + lagMarginBlocks);
    }
    this.window = window;
    this.gossip = gossip;
    this.lagMarginBlocks = lagMarginBlocks;
    this.pollIntervalMillis = Math.max(1L, pollIntervalMillis);
    this.reanchor = reanchor;
    this.running = running;
    this.nanoClock = nanoClock;
    this.localStall = new CarryStallDetector(stallDeadlineNanos, nanoClock.getAsLong());
  }

  /**
   * The pure SW-1a judgement at {@code nowNanos}: the fleet-leader iff the served tip has been
   * frozen past the stall deadline <b>and</b> a still-fresh sibling leads it by more than the lag
   * margin; empty otherwise. Advances the internal {@link CarryStallDetector} timer (it must
   * observe every sample), so a background loop calls it once per poll.
   *
   * <p>Empty in the safe cases: a moving tip resets the freeze timer; a machine at (or within the
   * margin of) the fleet-leading tip is never stalled even while momentarily quiet; and no fresh
   * gossip means no target (never re-anchor blindly).
   */
  Optional<SwarmTipGossip.Leader> stalledLeader(long nowNanos) {
    long localBlock = window.tipBlockNo();
    boolean frozen = localStall.stalled(localBlock, nowNanos);
    if (!frozen) {
      return Optional.empty(); // the served tip is still advancing — healthy
    }
    Optional<SwarmTipGossip.Leader> leader = gossip.leadingTip(nowNanos);
    if (leader.isEmpty() || leader.get().blockNo() <= localBlock + lagMarginBlocks) {
      // At/near the fleet-leading tip (a quiet chain, NOT a stall), or nothing fresh to chase.
      return Optional.empty();
    }
    return leader;
  }

  /**
   * One deterministic poll iteration: judge staleness and, when maybe-stale, drive the directed
   * re-anchor to the leader. Package-private so a regression can step the watchdog without racing a
   * background thread.
   */
  void tickOnce() {
    stalledLeader(nanoClock.getAsLong()).ifPresent(reanchor::reanchorTo);
  }

  /** Begin the background staleness poll on a virtual thread until {@code running} goes false. */
  void start() {
    Thread.ofVirtual()
        .name("swarm-backhaul-watchdog")
        .start(
            () -> {
              while (running.getAsBoolean()) {
                try {
                  Thread.sleep(pollIntervalMillis);
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  return;
                }
                if (!running.getAsBoolean()) {
                  return;
                }
                try {
                  tickOnce();
                } catch (RuntimeException e) {
                  // A watchdog must never take the swarm down: log and keep sampling.
                  System.err.println("swarm backhaul watchdog poll failed, continuing: " + e);
                }
              }
            });
  }
}
