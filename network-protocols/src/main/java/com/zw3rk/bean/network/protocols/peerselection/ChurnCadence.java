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

import java.util.Random;
import java.util.function.LongSupplier;

/**
 * A boolean churn-cadence gate: {@link #churnDue()} returns {@code true} at most once per churn
 * interval (base interval + per-cycle jitter), and holds it {@code false} in between. It carries
 * the reference {@code PeerSelection/Churn.hs} timing (deadline {@code 3300 s + U[0,600]},
 * bulk-sync {@code 900 s + U[0,60]}) into a form the {@code StickyPeers} follow-set churn can
 * consult, without pulling in the full {@link ChurnScheduler} reduce/restore-with-window machinery
 * — which is coupled to {@link PeerSelectionTargets} and the governor's above/below-target guards,
 * and does not fit the poll-a-supplier model of the production multi-peer follow.
 *
 * <p><b>Why this exists (task #144).</b> The production follow set was re-rolling a fixed fraction
 * (25 %) of its peers on <em>every</em> reconcile (~60 s), thrashing the peer set so the peer that
 * would have delivered the current tip was perpetually just-evicted or not-yet-hot — keeping the
 * adopted tip stale. The reference churns <em>slowly</em>: it rotates a small fraction only once
 * per ~55 min (caught-up) or ~15 min (bulk sync). This gate drives that cadence.
 *
 * <p><b>Time + jitter are injected</b> (a wall-clock-millis {@link LongSupplier} and a {@link
 * Random}) exactly like {@link ChurnScheduler}, so the live loop wires {@code
 * System::currentTimeMillis} + a fresh {@code Random}, while tests advance a fake clock with a
 * seeded RNG and assert the interval/jitter deterministically. The gate is single-consumer (the
 * reconcile loop / the follow-set supplier), so its {@code nextChurnAtMillis} is a plain field with
 * no cross-thread sharing.
 */
public final class ChurnCadence {

  private final long baseIntervalMillis;
  private final long maxFuzzMillis;
  private final LongSupplier nowMillis;
  private final Random rng;

  // Touched only by the single consuming thread (the reconcile-loop supplier) — no synchronization.
  private long nextChurnAtMillis;

  /**
   * @param baseIntervalMillis the minimum gap between two churns (must be &gt; 0)
   * @param maxFuzzMillis the maximum extra jitter added per cycle so peers do not churn in lockstep
   *     (clamped to &ge; 0)
   * @param nowMillis the wall-clock source (millis)
   * @param rng the jitter source
   */
  public ChurnCadence(
      long baseIntervalMillis, long maxFuzzMillis, LongSupplier nowMillis, Random rng) {
    if (baseIntervalMillis <= 0) {
      throw new IllegalArgumentException("baseIntervalMillis must be > 0: " + baseIntervalMillis);
    }
    this.baseIntervalMillis = baseIntervalMillis;
    this.maxFuzzMillis = Math.max(0L, maxFuzzMillis);
    this.nowMillis = nowMillis;
    this.rng = rng;
    // Schedule the first churn one full (jittered) interval out — so a freshly-started node holds
    // its initial follow set stable and does not churn on the very first reconcile.
    this.nextChurnAtMillis = nowMillis.getAsLong() + scheduleGap();
  }

  /** The reference deadline (caught-up Praos) cadence: {@code 3300 s + U[0,600]}. */
  public static ChurnCadence deadline(LongSupplier nowMillis, Random rng) {
    return new ChurnCadence(
        Churn.DEADLINE_INTERVAL.toMillis(), Churn.DEADLINE_MAX_FUZZ.toMillis(), nowMillis, rng);
  }

  /** The reference bulk-sync / Genesis cadence: {@code 900 s + U[0,60]}. */
  public static ChurnCadence bulkSync(LongSupplier nowMillis, Random rng) {
    return new ChurnCadence(
        Churn.BULK_INTERVAL.toMillis(), Churn.BULK_MAX_FUZZ.toMillis(), nowMillis, rng);
  }

  /**
   * A cadence with a custom base interval (per-net tuning) whose jitter tracks the reference
   * deadline ratio ({@code 600/3300 = 6/33 ≈ 18.2 %}). At the reference {@code 3300 s} this yields
   * exactly the reference {@code 600 s} fuzz; at any other interval it yields a bounded,
   * proportional jitter.
   */
  public static ChurnCadence forInterval(
      long baseIntervalMillis, LongSupplier nowMillis, Random rng) {
    return new ChurnCadence(baseIntervalMillis, baseIntervalMillis * 6 / 33, nowMillis, rng);
  }

  /** One (jittered) interval: {@code base + U[0, maxFuzz]}. */
  private long scheduleGap() {
    long fuzz = maxFuzzMillis == 0 ? 0 : Math.floorMod(rng.nextLong(), maxFuzzMillis + 1);
    return baseIntervalMillis + fuzz;
  }

  /**
   * {@code true} iff a churn is due now — i.e. at least one (jittered) interval has elapsed since
   * the last churn. Side-effecting: when it returns {@code true} it re-arms the schedule one fresh
   * (jittered) interval into the future, so a churn fires at most once per interval however often
   * this is polled (the reconcile loop calls it every reconcile <em>and</em> after every fast
   * eviction). Idempotent-returning-{@code false} between edges.
   */
  public boolean churnDue() {
    long now = nowMillis.getAsLong();
    if (now < nextChurnAtMillis) {
      return false;
    }
    nextChurnAtMillis = now + scheduleGap();
    return true;
  }

  public long baseIntervalMillis() {
    return baseIntervalMillis;
  }

  public long maxFuzzMillis() {
    return maxFuzzMillis;
  }

  /** The wall-clock millis at which the next churn becomes due (for observability/tests). */
  public long nextChurnAtMillis() {
    return nextChurnAtMillis;
  }
}
