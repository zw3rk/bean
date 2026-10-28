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

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.node.ForgeSyncGate;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongUnaryOperator;
import java.util.function.Supplier;

/**
 * Leader-only forgeable gate: before forging a led slot, wait briefly for a block bean already
 * knows about but has not adopted yet.
 *
 * <p>With the body pre-built, our block leaves ~10 ms after the slot starts, while other pools'
 * blocks reach bean's tip about a second after their slot. A block of slot S-1 is therefore often a
 * validated candidate (the multi-peer follower's best candidate) before it is the tip. Forging at
 * S+0.01 s would publish a sibling and start a VRF race we lose half the time; waiting for the
 * block and building on top avoids the race.
 *
 * <p>Pending means: the best validated candidate is strictly higher than bean's tip and its tip
 * slot is before the led slot. The wait blocks on {@link ChainDb#awaitTipChange} (the dedicated
 * tip-change condition, no lock the follow thread needs) and is bounded by {@code waitMs} and by
 * the time left in the slot minus {@link #BUILD_RESERVE_NANOS}. It never gives the slot up: after
 * the wait (adopted or not) the inner gate decides on the then-current tip, and a timeout simply
 * forges on the tip we have. A pre-built body is keyed by tip hash, so a moved tip misses the cache
 * and builds fresh.
 */
public final class ForgePendingWait {

  /** System property: wait bound in ms (default 400, 0 disables the wait and the stale skip). */
  public static final String PROPERTY = "cardano.bean.forge.waitForPendingMs";

  public static final long DEFAULT_WAIT_MS = 400L;

  /** Time kept free in the slot for one build after the wait. */
  static final long BUILD_RESERVE_NANOS = Duration.ofMillis(150).toNanos();

  private static final System.Logger LOG = System.getLogger(ForgePendingWait.class.getName());

  /** Process-wide outcome counters and total waited time. */
  public static final class Stats {
    private final AtomicLong adopted = new AtomicLong();
    private final AtomicLong timeout = new AtomicLong();
    private final AtomicLong none = new AtomicLong();
    private final AtomicLong waitedMs = new AtomicLong();

    public long adopted() {
      return adopted.get();
    }

    public long timeout() {
      return timeout.get();
    }

    public long none() {
      return none.get();
    }

    public long waitedMs() {
      return waitedMs.get();
    }

    /** Prometheus text for the outcome counters and the summed wait. */
    public String prometheus() {
      return "# HELP bean_forge_pending_wait_total Led slots by pending-block wait outcome\n"
          + "# TYPE bean_forge_pending_wait_total counter\n"
          + "bean_forge_pending_wait_total{outcome=\"adopted\"} "
          + adopted.get()
          + "\nbean_forge_pending_wait_total{outcome=\"timeout\"} "
          + timeout.get()
          + "\nbean_forge_pending_wait_total{outcome=\"none\"} "
          + none.get()
          + "\n# HELP bean_forge_pending_wait_ms_total Milliseconds spent waiting for a pending"
          + " block\n# TYPE bean_forge_pending_wait_ms_total counter\n"
          + "bean_forge_pending_wait_ms_total "
          + waitedMs.get()
          + "\n";
    }
  }

  private ForgePendingWait() {}

  /** The configured bound from {@link #PROPERTY}; non-numeric falls back to the default. */
  public static long configuredWaitMs() {
    try {
      return Math.max(
          0L, Long.parseLong(System.getProperty(PROPERTY, Long.toString(DEFAULT_WAIT_MS))));
    } catch (NumberFormatException e) {
      return DEFAULT_WAIT_MS;
    }
  }

  /**
   * Wrap {@code inner} (may be null = forge on the tip) with the pending wait. {@code waitMs <= 0}
   * returns {@code inner} unchanged.
   *
   * @param candidate the follower's best validated candidate snapshot (may return null)
   * @param slotRemainingNanos nanoseconds left in a slot (the same source the re-forge uses)
   */
  public static ForgeLoop.ForgeableGate wrap(
      ForgeLoop.ForgeableGate inner,
      ChainDb chainDb,
      Supplier<ForgeSyncGate.BestCandidateTip> candidate,
      LongUnaryOperator slotRemainingNanos,
      long waitMs,
      Stats stats) {
    if (waitMs <= 0) {
      return inner;
    }
    return (leaderSlot, tip) -> {
      Optional<StoredBlock> now =
          await(leaderSlot, tip, chainDb, candidate, slotRemainingNanos, waitMs, stats);
      return inner == null ? ForgeLoop.Verdict.forgeOn(now) : inner.decide(leaderSlot, now);
    };
  }

  private static Optional<StoredBlock> await(
      long leaderSlot,
      Optional<StoredBlock> tip,
      ChainDb chainDb,
      Supplier<ForgeSyncGate.BestCandidateTip> candidate,
      LongUnaryOperator slotRemainingNanos,
      long waitMs,
      Stats stats) {
    ForgeSyncGate.BestCandidateTip best = candidate.get();
    long tipBlock = tip.map(StoredBlock::blockNo).orElse(Long.MIN_VALUE);
    if (best == null
        || tip.isEmpty()
        || best.view().blockNo() <= tipBlock
        || best.view().slot() >= leaderSlot) {
      stats.none.incrementAndGet();
      return tip;
    }
    long target = best.view().blockNo();
    long startNanos = System.nanoTime();
    long budgetNanos =
        Math.min(
            Duration.ofMillis(waitMs).toNanos(),
            slotRemainingNanos.applyAsLong(leaderSlot) - BUILD_RESERVE_NANOS);
    if (budgetNanos <= 0) {
      stats.timeout.incrementAndGet();
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚒️  slot %d: no time to wait for pending block %d, forging on tip %d",
              leaderSlot, target, tipBlock));
      return tip;
    }
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "⚒️  slot %d: waiting up to %d ms for pending block %d (tip %d)",
            leaderSlot, budgetNanos / 1_000_000L, target, tipBlock));
    long deadline = startNanos + budgetNanos;
    Optional<StoredBlock> cur;
    boolean adopted = false;
    while (true) {
      long version = chainDb.tipVersion(); // read BEFORE the check: no missed wake-up
      cur = chainDb.tip();
      if (cur.map(StoredBlock::blockNo).orElse(Long.MIN_VALUE) >= target) {
        adopted = true;
        break;
      }
      long left = deadline - System.nanoTime();
      if (left <= 0 || chainDb.isClosed()) {
        break;
      }
      chainDb.awaitTipChange(version, Duration.ofNanos(left));
    }
    long waited = (System.nanoTime() - startNanos) / 1_000_000L;
    stats.waitedMs.addAndGet(waited);
    if (adopted) {
      stats.adopted.incrementAndGet();
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚒️  slot %d: pending block %d adopted after %d ms", leaderSlot, target, waited));
    } else {
      stats.timeout.incrementAndGet();
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚒️  slot %d: pending block %d timed out after %d ms, forging on tip %d",
              leaderSlot, target, waited, cur.map(StoredBlock::blockNo).orElse(Long.MIN_VALUE)));
    }
    return cur;
  }
}
