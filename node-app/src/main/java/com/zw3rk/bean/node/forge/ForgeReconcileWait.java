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

  private ForgeReconcileWait() {}

  /** Whether a bound of {@code waitMs} turns the wait on. */
  public static boolean active(long waitMs) {
    return waitMs > 0;
  }

  /** The configured bound; absent, negative or non-numeric means off. */
  public static long configuredWaitMs() {
    try {
      return Math.max(0L, Long.parseLong(System.getProperty(PROPERTY, "0").trim()));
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

  /**
   * The wait configuration the readiness gate carries: what to wait on, how long, and how the
   * elapsed time of the led slot is read. {@code nanoTime} and {@code slotElapsedNanos} are
   * injected so a simulated clock can drive the wait.
   */
  public record Config(
      ForgePendingWait.Readiness readiness,
      long waitMs,
      LongUnaryOperator slotElapsedNanos,
      LongSupplier nanoTime,
      Stats stats) {}

  /**
   * Wait until {@code readiness.ready(tip)} holds or the budget ({@code waitMs} from the start of
   * {@code slot}, never negative) is spent. Versions are read before the check they guard, so no
   * publication is missed.
   *
   * @return whether readiness held when the wait ended
   */
  public static boolean await(Config cfg, long slot, Optional<StoredBlock> tip) {
    long start = cfg.nanoTime().getAsLong();
    long budget =
        Duration.ofMillis(cfg.waitMs()).toNanos()
            - Math.max(0L, cfg.slotElapsedNanos().applyAsLong(slot));
    long deadline = start + Math.max(0L, budget);
    boolean ready;
    while (true) {
      long version = cfg.readiness().version();
      ready = cfg.readiness().ready(tip);
      if (ready) {
        break;
      }
      long left = deadline - cfg.nanoTime().getAsLong();
      if (left <= 0) {
        break;
      }
      cfg.readiness().await(version, Duration.ofNanos(left));
    }
    long waited = (cfg.nanoTime().getAsLong() - start) / 1_000_000L;
    cfg.stats().waitedMs.addAndGet(waited);
    (ready ? cfg.stats().passed : cfg.stats().timeout).incrementAndGet();
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "⚒️  slot %d: mempool %s at the selected tip after waiting %d ms (budget %d ms from"
                + " slot start)",
            slot, ready ? "reconciled" : "still not reconciled", waited, cfg.waitMs()));
    return ready;
  }
}
