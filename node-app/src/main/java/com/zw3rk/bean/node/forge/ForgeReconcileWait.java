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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.LongUnaryOperator;
import java.util.function.Supplier;

/**
 * Bounded wait for the mempool to finish reconciling with the tip the forge selected (E27).
 *
 * <p>The #204 readiness check skips a led slot when the mempool's reconciled point lags the
 * selected tip, because a body drawn from state that predates the tip is invalid. Under a flood the
 * reconcile of a 10,000-transaction mempool takes a few hundred milliseconds (some seconds in the
 * tail), and a tip adopted a few tens of milliseconds before the slot is still being reconciled
 * when the slot starts. The reconcile is finishing, not stuck: waiting for it costs a few hundred
 * milliseconds of block lateness, skipping costs the slot.
 *
 * <p>This class only waits; it never decides. The caller re-runs the whole readiness check after
 * the wait, so a block is still built only from a mempool reconciled at exactly the selected tip
 * (#204 is not weakened) and a wait that times out leaves the verdict where it was. The wait blocks
 * on the mempool's dedicated change signal ({@code Mempool#awaitRevalidatedChange}), a lock that
 * only the publisher takes for an instant; it holds no ForgeLoop monitor (the gate runs between
 * the synchronized phases) and no mempool or chain-store lock.
 *
 * <p>Default OFF ({@value #PROPERTY}{@code =0}).
 */
public final class ForgeReconcileWait {

  /** System property: wait bound in ms measured from the start of the led slot (0 = off). */
  public static final String PROPERTY = "cardano.bean.forge.reconcileWait";

  private static final System.Logger LOG = System.getLogger(ForgeReconcileWait.class.getName());

  /**
   * AD131: upper bound of a configured wait, so {@code Duration.ofMillis(ms).toNanos()} cannot
   * overflow (same bound as {@code ForgeCertifyingEbBudget.MAX_MS}).
   */
  public static final long MAX_MS = Long.MAX_VALUE / 4 / 1_000_000L;

  private ForgeReconcileWait() {}

  /** Whether a bound of {@code waitMs} turns the wait on. */
  public static boolean active(long waitMs) {
    return waitMs > 0;
  }

  /** The configured bound; absent, negative or non-numeric means off. */
  public static long configuredWaitMs() {
    try {
      return Math.max(
          0L, Math.min(MAX_MS, Long.parseLong(System.getProperty(PROPERTY, "0").trim())));
    } catch (NumberFormatException e) {
      return 0L;
    }
  }

  /** The boot-line spelling: {@code off} or {@code on(<ms>ms)}. */
  public static String describe(long waitMs) {
    return active(waitMs) ? "on(" + waitMs + "ms)" : "off";
  }

  /** Outcomes of the wait, one count per consulted led slot. */
  public static final class Stats {
    private final AtomicLong passed = new AtomicLong();
    private final AtomicLong timeout = new AtomicLong();
    private final AtomicLong notApplicable = new AtomicLong();
    private final AtomicLong waitedMs = new AtomicLong();
    private final ForgeSlotWait slotWait = new ForgeSlotWait();

    /** The waiting of the current led slot (the certifying EB budget leaves it out). */
    public ForgeSlotWait slotWait() {
      return slotWait;
    }

    public long passed() {
      return passed.get();
    }

    public long timeout() {
      return timeout.get();
    }

    public long notApplicable() {
      return notApplicable.get();
    }

    public long waitedMs() {
      return waitedMs.get();
    }

    /** No wait was needed: the mempool was ready, or the gate vetoed for another reason. */
    public void countNotApplicable() {
      notApplicable.incrementAndGet();
    }

    /** Prometheus text for the outcome counters and the summed wait. */
    public String prometheus() {
      return "# HELP bean_forge_reconcile_wait_total Led slots by mempool-reconcile wait outcome\n"
          + "# TYPE bean_forge_reconcile_wait_total counter\n"
          + "bean_forge_reconcile_wait_total{result=\"passed\"} "
          + passed.get()
          + "\nbean_forge_reconcile_wait_total{result=\"timeout\"} "
          + timeout.get()
          + "\nbean_forge_reconcile_wait_total{result=\"not-applicable\"} "
          + notApplicable.get()
          + "\n# HELP bean_forge_reconcile_wait_ms_total Milliseconds spent waiting for the"
          + " mempool to reconcile\n# TYPE bean_forge_reconcile_wait_ms_total counter\n"
          + "bean_forge_reconcile_wait_ms_total "
          + waitedMs.get()
          + "\n";
    }
  }

  /** Longest single block on the reconcile signal: the chain tip is re-read between slices. */
  static final Duration TIP_POLL = Duration.ofMillis(25);

  /**
   * The wait configuration the readiness gate carries: what to wait on, how long, and how the
   * clock and the chain tip are read. Everything time-related is injected so a simulated clock can
   * drive the wait.
   *
   * @param readiness the mempool's reconcile signal
   * @param waitMs the bound, in ms from the start of the led slot
   * @param slotElapsedNanos nanoseconds since the start of the given slot
   * @param slotRemainingNanos nanoseconds left in the given slot
   * @param buildNanos the last measured build+append duration (0 if none yet)
   * @param nanoTime the monotonic clock
   * @param tip the chain tip, re-read while waiting (null: the tip handed to {@link #await})
   * @param stats outcome counters
   */
  public record Config(
      ForgePendingWait.Readiness readiness,
      long waitMs,
      LongUnaryOperator slotElapsedNanos,
      LongUnaryOperator slotRemainingNanos,
      LongSupplier buildNanos,
      LongSupplier nanoTime,
      Supplier<Optional<StoredBlock>> tip,
      Stats stats) {}

  /**
   * Wait until the mempool is reconciled at the CURRENT chain tip, or the budget is spent.
   *
   * <p>The budget ends at the earlier of {@code waitMs} after the start of the slot and the time
   * the build needs before the slot ends (the longer of {@link
   * ForgePendingWait#MIN_BUILD_RESERVE_NANOS} and the last measured build). After a successful wait
   * the body pre-build is a guaranteed miss (its key carries the reconciled point), so the build is
   * a fresh pack and needs that reserve. A block forged after the wait still carries slot S (its
   * header slot is fixed by leadership, not by when it is built); the reserve only bounds how late
   * it leaves.
   *
   * <p>The tip is re-read between 25 ms slices and readiness is judged at the tip as it is NOW, so
   * a tip that moves during the wait is followed rather than waited past: the caller re-runs its
   * gate against {@code tip.get()} afterwards. Versions are read before the check they guard, so no
   * publication is missed.
   *
   * @return whether the mempool was reconciled at the chain tip when the wait ended
   */
  public static boolean await(Config cfg, long slot, Optional<StoredBlock> tipAtEntry) {
    long start = cfg.nanoTime().getAsLong();
    long reserve = Math.max(ForgePendingWait.MIN_BUILD_RESERVE_NANOS, cfg.buildNanos().getAsLong());
    long budget =
        Math.min(
            Duration.ofMillis(Math.max(0L, Math.min(MAX_MS, cfg.waitMs()))).toNanos()
                - Math.max(0L, cfg.slotElapsedNanos().applyAsLong(slot)),
            cfg.slotRemainingNanos().applyAsLong(slot) - reserve);
    long deadline = start + Math.max(0L, budget);
    boolean ready;
    while (true) {
      long version = cfg.readiness().version();
      Optional<StoredBlock> cur = cfg.tip() == null ? tipAtEntry : cfg.tip().get();
      ready = cfg.readiness().ready(cur);
      if (ready) {
        break;
      }
      long left = deadline - cfg.nanoTime().getAsLong();
      if (left <= 0) {
        break;
      }
      cfg.readiness().await(version, Duration.ofNanos(Math.min(left, TIP_POLL.toNanos())));
    }
    long waitedNanos = cfg.nanoTime().getAsLong() - start;
    long waited = waitedNanos / 1_000_000L;
    cfg.stats().waitedMs.addAndGet(waited);
    cfg.stats().slotWait.add(slot, waitedNanos);
    (ready ? cfg.stats().passed : cfg.stats().timeout).incrementAndGet();
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "⚒️  slot %d: mempool %s at the chain tip after waiting %d ms (budget %d ms: %d ms from"
                + " slot start, less a %d ms build reserve)",
            slot,
            ready ? "reconciled" : "still not reconciled",
            waited,
            Math.max(0L, budget) / 1_000_000L,
            cfg.waitMs(),
            reserve / 1_000_000L));
    return ready;
  }
}
