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

import java.time.Duration;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Drives the timed churn cadence: every churn interval it <b>reduces</b> the targets (so the
 * governor demotes the worst peers), holds them reduced for a short window (long enough for the
 * demotions to complete), then <b>restores</b> them (so the governor re-fills with fresh peers).
 * Continuously rotating a fraction of peers is the eclipse-resistance mechanism (mirrors {@code
 * PeerSelection/Churn.hs}, ouroboros-network@1671947b).
 *
 * <p>Time is injected (a monotonic-nanos {@link LongSupplier}) and the targets are written through
 * a {@link Consumer} sink — so the live loop wires {@code System::nanoTime} + {@code
 * loop::setTargets} and calls {@link #poll()} each idle iteration, while tests advance a fake clock
 * deterministically. The per-cycle timing fuzz (so peers don't churn in lockstep) is an injected
 * {@link LongSupplier} returning a nanos offset.
 */
public final class ChurnScheduler {

  private enum Phase {
    BASE,
    REDUCED
  }

  private final PeerSelectionTargets baseTargets;
  private final PeerSelectionTargets reducedTargets;
  private final long intervalNanos;
  private final long reduceWindowNanos;
  private final LongSupplier fuzzNanos;
  private final Consumer<PeerSelectionTargets> sink;
  private final LongSupplier nowNanos;

  private Phase phase = Phase.BASE;
  private long nextTransitionAt;

  public ChurnScheduler(
      PeerSelectionTargets baseTargets,
      Duration interval,
      Duration reduceWindow,
      LongSupplier fuzzNanos,
      Consumer<PeerSelectionTargets> sink,
      LongSupplier nowNanos) {
    this.baseTargets = baseTargets;
    this.reducedTargets = Churn.reduce(baseTargets);
    this.intervalNanos = interval.toNanos();
    this.reduceWindowNanos = reduceWindow.toNanos();
    this.fuzzNanos = fuzzNanos;
    this.sink = sink;
    this.nowNanos = nowNanos;
    this.nextTransitionAt = nowNanos.getAsLong() + intervalNanos + fuzzNanos.getAsLong();
  }

  /** A deadline (caught-up) churn scheduler: 55-min interval, 5-min reduce window, ≤10-min fuzz. */
  public static ChurnScheduler deadline(
      PeerSelectionTargets base,
      LongSupplier fuzzNanos,
      Consumer<PeerSelectionTargets> sink,
      LongSupplier nowNanos) {
    return new ChurnScheduler(
        base, Churn.DEADLINE_INTERVAL, Duration.ofSeconds(300), fuzzNanos, sink, nowNanos);
  }

  /**
   * Advance the scheduler against the current clock: on the interval edge reduce the targets; after
   * the reduce window restore them. Returns {@code true} iff a transition fired this call.
   * Idempotent between edges — call it as often as convenient (e.g. each control-loop idle tick).
   */
  public boolean poll() {
    long now = nowNanos.getAsLong();
    if (now < nextTransitionAt) {
      return false;
    }
    switch (phase) {
      case BASE -> {
        sink.accept(reducedTargets);
        phase = Phase.REDUCED;
        nextTransitionAt = now + reduceWindowNanos;
      }
      case REDUCED -> {
        sink.accept(baseTargets);
        phase = Phase.BASE;
        nextTransitionAt = now + intervalNanos + fuzzNanos.getAsLong();
      }
    }
    return true;
  }
}
