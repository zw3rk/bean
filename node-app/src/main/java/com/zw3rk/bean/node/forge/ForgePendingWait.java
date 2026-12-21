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
import java.util.function.LongSupplier;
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
 * <p>Pending means: the best validated candidate is exactly one block above bean's tip and its tip
 * slot is before the led slot (the adjacent sibling race). A larger gap cannot be caught up by
 * waiting and skips, as does a candidate that grows past tip + 1 during the wait: a block on that
 * tip is a sure orphan (the #101/#177 class).
 *
 * <p>The wait blocks on {@link ChainDb#awaitTipChange} (the dedicated tip-change condition, no lock
 * the follow thread needs). Once the tip reaches the target it keeps waiting, within the same
 * budget, for the {@link Readiness} the inner gate needs (the mempool reconciled at the new tip:
 * adoption appends first and applies the sinks after), so the block is a full one. The budget is
 * {@code waitMs} and the time left in the slot minus a build reserve (the longer of {@link
 * #MIN_BUILD_RESERVE_NANOS} and the last measured build). It does not give the slot up otherwise:
 * after the wait (adopted, timed out, or readiness not reached) the inner gate decides on the
 * current tip. A pre-built body is keyed by tip hash, so a moved tip misses the cache and builds
 * fresh.
 */
public final class ForgePendingWait {

  /** System property: wait bound in ms (default 400, 0 disables the wait and the stale skip). */
  public static final String PROPERTY = "cardano.bean.forge.waitForPendingMs";

  public static final long DEFAULT_WAIT_MS = 400L;

  /** Minimum time kept free in the slot for one build after the wait. */
  static final long MIN_BUILD_RESERVE_NANOS = Duration.ofMillis(150).toNanos();

  private static final System.Logger LOG = System.getLogger(ForgePendingWait.class.getName());

  /** Process-wide outcome counters and total waited time; one count per led slot. */
  public static final class Stats {
    private final AtomicLong adopted = new AtomicLong();
    private final AtomicLong timeout = new AtomicLong();
    private final AtomicLong none = new AtomicLong();
    private final AtomicLong skipped = new AtomicLong();
    private final AtomicLong closed = new AtomicLong();
    private final AtomicLong waitedMs = new AtomicLong();
    private final ForgeSlotWait slotWait = new ForgeSlotWait();

    /** The waiting of the current led slot (the certifying EB budget leaves it out). */
    public ForgeSlotWait slotWait() {
      return slotWait;
    }

    public long adopted() {
      return adopted.get();
    }

    public long timeout() {
      return timeout.get();
    }

    public long none() {
      return none.get();
    }

    public long skipped() {
      return skipped.get();
    }

    public long closed() {
      return closed.get();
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
          + "\nbean_forge_pending_wait_total{outcome=\"skipped\"} "
          + skipped.get()
          + "\nbean_forge_pending_wait_total{outcome=\"closed\"} "
          + closed.get()
          + "\n# HELP bean_forge_pending_wait_ms_total Milliseconds spent waiting for a pending"
          + " block\n# TYPE bean_forge_pending_wait_ms_total counter\n"
          + "bean_forge_pending_wait_ms_total "
          + waitedMs.get()
          + "\n";
    }
  }

  /** What the inner gate needs before it will build a full block on a given tip. */
  public interface Readiness {
    /** Whether a full block can be built on {@code tip} now. */
    boolean ready(Optional<StoredBlock> tip);

    /** Change counter, read BEFORE {@link #ready} so a publication is never missed. */
    long version();

    /** Block until the counter moves past {@code lastSeen} or the timeout elapses. */
    void await(long lastSeen, Duration timeout);
  }

  private ForgePendingWait() {}

  /**
   * Whether a bound of {@code waitMs} wires the wait at all ({@link #wrap} returns inner if not).
   */
  public static boolean active(long waitMs) {
    return waitMs > 0;
  }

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
   * returns {@code inner} unchanged. The wait runs once per led slot: a second consult for the same
   * slot (the TIP_MOVED re-forge) goes straight to {@code inner}, so it neither consumes the time
   * the re-forge guard reserved nor counts twice.
   *
   * @param candidate the follower's best validated candidate snapshot (may return null)
   * @param slotRemainingNanos nanoseconds left in a slot (the same source the re-forge uses)
   * @param buildNanos the last measured build+append duration (0 if none yet)
   * @param readiness readiness the inner gate needs after the tip moves, or null for none
   */
  public static ForgeLoop.ForgeableGate wrap(
      ForgeLoop.ForgeableGate inner,
      ChainDb chainDb,
      Supplier<ForgeSyncGate.BestCandidateTip> candidate,
      LongUnaryOperator slotRemainingNanos,
      LongSupplier buildNanos,
      Readiness readiness,
      long waitMs,
      Stats stats) {
    // Legacy candidate-only seam: adapt to the atomic snapshot form (INACTIVE boosts). With
    // innerWaitsForGap (the ENFORCE forge veto) a validated candidate two or more blocks above
    // the tip at entry is not skipped here — the bounded late-spin owns that case.
    return wrap(
        inner,
        chainDb,
        () ->
            new ForgeSyncGate.ForgeGateSnapshot(
                candidate == null ? null : candidate.get(),
                ForgeSyncGate.WeightedBoosts.INACTIVE,
                null),
        slotRemainingNanos,
        buildNanos,
        readiness,
        waitMs,
        stats,
        false);
  }

  /**
   * As the overload above, plus the follower's normalized boosts: when active (and bound to the
   * current tip), pending/skip decisions compare TOTAL WEIGHT, so a shorter-but-heavier boosted
   * chain is never forge-suppressed by raw blockNo and a longer-but-lighter candidate never blocks
   * forging on our heavier chain.
   */
  public static ForgeLoop.ForgeableGate wrap(
      ForgeLoop.ForgeableGate inner,
      ChainDb chainDb,
      Supplier<ForgeSyncGate.BestCandidateTip> candidate,
      LongUnaryOperator slotRemainingNanos,
      LongSupplier buildNanos,
      Readiness readiness,
      long waitMs,
      Stats stats,
      boolean innerWaitsForGap,
      Supplier<ForgeSyncGate.WeightedBoosts> weightedBoosts) {
    // Legacy separate-supplier seam (tests): adapt to ONE snapshot read per evaluation point.
    // The production path uses the ForgeGateSnapshot overload below so (best, boosts) is atomic.
    return wrap(
        inner,
        chainDb,
        () -> {
          ForgeSyncGate.WeightedBoosts b = weightedBoosts == null ? null : weightedBoosts.get();
          return new ForgeSyncGate.ForgeGateSnapshot(
              candidate == null ? null : candidate.get(),
              b == null ? ForgeSyncGate.WeightedBoosts.INACTIVE : b,
              null);
        },
        slotRemainingNanos,
        buildNanos,
        readiness,
        waitMs,
        stats,
        innerWaitsForGap);
  }

  /**
   * As the overload above, but candidate + boosts come from ONE atomic {@link
   * ForgeSyncGate.ForgeGateSnapshot} read per evaluation point (BLOCKER-3: no torn {@code (best,
   * boosts)} pair on an unchanged our-tip hash). Null supplier / null snapshot ⇒ legacy
   * height-only pending logic.
   */
  public static ForgeLoop.ForgeableGate wrap(
      ForgeLoop.ForgeableGate inner,
      ChainDb chainDb,
      Supplier<ForgeSyncGate.ForgeGateSnapshot> forgeGateSnapshot,
      LongUnaryOperator slotRemainingNanos,
      LongSupplier buildNanos,
      Readiness readiness,
      long waitMs,
      Stats stats,
      boolean innerWaitsForGap) {
    if (!active(waitMs)) {
      return inner;
    }
    AtomicLong lastWaitedSlot = new AtomicLong(Long.MIN_VALUE);
    return (leaderSlot, tip) -> {
      Optional<StoredBlock> now = tip;
      if (lastWaitedSlot.getAndSet(leaderSlot) != leaderSlot) {
        Outcome o =
            await(
                leaderSlot,
                tip,
                chainDb,
                forgeGateSnapshot,
                slotRemainingNanos,
                buildNanos,
                readiness,
                waitMs,
                stats,
                innerWaitsForGap);
        if (o.skip()) {
          return ForgeLoop.Verdict.skip();
        }
        now = o.tip();
      }
      return inner == null ? ForgeLoop.Verdict.forgeOn(now) : inner.decide(leaderSlot, now);
    };
  }

  private record Outcome(Optional<StoredBlock> tip, boolean skip) {}

  /** BLOCKER-3: boosts from ONE already-read snapshot, bound to {@code tip} (null when absent). */
  private static ForgeSyncGate.WeightedBoosts boostsOf(
      ForgeSyncGate.ForgeGateSnapshot snap, Optional<StoredBlock> tip) {
    if (snap == null) {
      return null;
    }
    return snap.boostsForCurrentTip(tip.map(StoredBlock::hash).orElse(null));
  }

  private static long blockNo(Optional<StoredBlock> tip) {
    return tip.map(StoredBlock::blockNo).orElse(Long.MIN_VALUE);
  }

  private static Outcome await(
      long leaderSlot,
      Optional<StoredBlock> tip,
      ChainDb chainDb,
      Supplier<ForgeSyncGate.ForgeGateSnapshot> forgeGateSnapshot,
      LongUnaryOperator slotRemainingNanos,
      LongSupplier buildNanos,
      Readiness readiness,
      long waitMs,
      Stats stats,
      boolean innerWaitsForGap) {
    // BLOCKER-3: ONE atomic snapshot read — best + boosts from the same publication.
    ForgeSyncGate.ForgeGateSnapshot snap =
        forgeGateSnapshot == null ? null : forgeGateSnapshot.get();
    ForgeSyncGate.BestCandidateTip best = snap == null ? null : snap.best();
    long tipBlock = blockNo(tip);
    ForgeSyncGate.WeightedBoosts boosts = boostsOf(snap, tip);
    boolean weighted = boosts != null && boosts.active();
    long ourTotal = weighted ? ForgeSyncGate.saturatingAdd(tipBlock, boosts.ourBoost()) : 0L;
    long candTotal =
        weighted && best != null
            ? ForgeSyncGate.saturatingAdd(best.view().blockNo(), boosts.candBoost())
            : 0L;
    if (best == null || tip.isEmpty()) {
      stats.none.incrementAndGet();
      return new Outcome(tip, false);
    }
    if (weighted) {
      if (Long.compareUnsigned(candTotal, ourTotal) <= 0) {
        stats.none.incrementAndGet(); // not heavier: never suppress forging on our heavier chain
        return new Outcome(tip, false);
      }
      if (ForgeSyncGate.atLeastTwoHeavier(candTotal, ourTotal)) {
        if (innerWaitsForGap) {
          stats.none.incrementAndGet();
          return new Outcome(tip, false);
        }
        stats.skipped.incrementAndGet();
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "⚒️  slot %d: candidate weight %d is >=2 above tip weight %d (block %d vs %d),"
                    + " skipping rather than forging a born-orphan",
                leaderSlot, candTotal, ourTotal, best.view().blockNo(), tipBlock));
        return new Outcome(tip, true);
      }
      // Exactly one weight ahead: a fair battle. Only the linear +1-block pending case waits
      // for adoption below; a shorter-but-heavier-by-one fork forges now.
      if (best.view().blockNo() != tipBlock + 1) {
        stats.none.incrementAndGet();
        return new Outcome(tip, false);
      }
    } else if (best.view().blockNo() <= tipBlock) {
      stats.none.incrementAndGet();
      return new Outcome(tip, false);
    }
    long target = best.view().blockNo();
    if (!weighted && target > tipBlock + 1 && innerWaitsForGap) {
      // E15 (f): the ENFORCE late-spin owns this case and can wait for the tip to catch up; hand
      // it the slot instead of skipping before it ever runs.
      stats.none.incrementAndGet();
      return new Outcome(tip, false);
    }
    if (!weighted && target > tipBlock + 1) {
      // Waiting cannot catch up: a block on this tip is a sure orphan (the #101/#177 class).
      stats.skipped.incrementAndGet();
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚒️  slot %d: candidate block %d is %d above tip %d, skipping rather than forging a"
                  + " born-orphan",
              leaderSlot, target, target - tipBlock, tipBlock));
      return new Outcome(tip, true);
    }
    if (best.view().slot() >= leaderSlot) {
      stats.none.incrementAndGet(); // not from an earlier slot: not the adjacent sibling race
      return new Outcome(tip, false);
    }
    long startNanos = System.nanoTime();
    long reserve = Math.max(MIN_BUILD_RESERVE_NANOS, buildNanos.getAsLong());
    long budgetNanos =
        Math.min(
            Duration.ofMillis(waitMs).toNanos(),
            slotRemainingNanos.applyAsLong(leaderSlot) - reserve);
    if (budgetNanos <= 0) {
      stats.timeout.incrementAndGet();
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚒️  slot %d: no time to wait for pending block %d, forging on tip %d",
              leaderSlot, target, tipBlock));
      return new Outcome(tip, false);
    }
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "⚒️  slot %d: waiting up to %d ms for pending block %d (tip %d)",
            leaderSlot, budgetNanos / 1_000_000L, target, tipBlock));
    long deadline = startNanos + budgetNanos;
    Optional<StoredBlock> cur;
    boolean adopted = false;
    boolean closed = false;
    boolean interrupted = false;
    boolean ready = false;
    long adoptedAfterMs = -1;
    while (true) {
      // Versions are read BEFORE the checks they guard: no missed wake-up.
      long tipVersion = chainDb.tipVersion();
      long readyVersion = readiness == null ? 0L : readiness.version();
      cur = chainDb.tip();
      if (blockNo(cur) >= target) {
        if (!adopted) {
          adopted = true;
          adoptedAfterMs = (System.nanoTime() - startNanos) / 1_000_000L;
        }
        // Appended is not applied: the sinks and the mempool reconcile after the append. Keep
        // waiting, in the same budget, until the inner gate's readiness holds at this tip.
        if (readiness == null || readiness.ready(cur)) {
          ready = true;
          break;
        }
      }
      long left = deadline - System.nanoTime();
      if (left <= 0) {
        break;
      }
      if (chainDb.isClosed()) {
        closed = true;
        break;
      }
      if (adopted) {
        readiness.await(readyVersion, Duration.ofNanos(left));
      } else {
        chainDb.awaitTipChange(tipVersion, Duration.ofNanos(left));
      }
      if (Thread.currentThread().isInterrupted()) {
        // E15 (g): the awaits re-set the flag and return at once, so without this check the loop
        // busy-spins to the deadline at shutdown. Leave the flag set for the caller; the slot is
        // skipped below.
        interrupted = true;
        break;
      }
    }
    long waitedNanos = System.nanoTime() - startNanos;
    long waited = waitedNanos / 1_000_000L;
    stats.waitedMs.addAndGet(waited);
    stats.slotWait.add(leaderSlot, waitedNanos);
    if (interrupted) {
      stats.closed.incrementAndGet(); // a shutdown, like a closed store
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚒️  slot %d: interrupted after %d ms while waiting for pending block %d",
              leaderSlot, waited, target));
      // Skip: an interrupted thread must not forge (the append would hit ClosedByInterrupt on the
      // volatile store, and the late-spin would busy-spin). Opus review of E15 (g).
      return new Outcome(cur, true);
    }
    if (closed) {
      stats.closed.incrementAndGet();
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚒️  slot %d: store closed while waiting for pending block %d", leaderSlot, target));
      return new Outcome(cur, false);
    }
    ForgeSyncGate.ForgeGateSnapshot afterSnap =
        forgeGateSnapshot == null ? null : forgeGateSnapshot.get();
    ForgeSyncGate.BestCandidateTip after = afterSnap == null ? null : afterSnap.best();
    ForgeSyncGate.WeightedBoosts afterBoosts = boostsOf(afterSnap, cur);
    boolean afterSkips;
    if (afterBoosts != null && afterBoosts.active() && after != null && cur.isPresent()) {
      long curTotal = ForgeSyncGate.saturatingAdd(blockNo(cur), afterBoosts.ourBoost());
      long afterTotal =
          ForgeSyncGate.saturatingAdd(after.view().blockNo(), afterBoosts.candBoost());
      afterSkips = ForgeSyncGate.atLeastTwoHeavier(afterTotal, curTotal);
    } else {
      afterSkips = after != null && after.view().blockNo() > blockNo(cur) + 1;
    }
    if (after != null && afterSkips) {
      stats.skipped.incrementAndGet();
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚒️  slot %d: candidate grew to block %d past tip %d after %d ms, skipping rather"
                  + " than forging a born-orphan",
              leaderSlot, after.view().blockNo(), blockNo(cur), waited));
      return new Outcome(cur, true);
    }
    if (adopted) {
      stats.adopted.incrementAndGet();
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚒️  slot %d: pending block %d adopted after %d ms%s",
              leaderSlot,
              target,
              adoptedAfterMs,
              ready
                  ? ""
                  : String.format(
                      ", mempool not reconciled at the new tip after %d ms, handing to the inner"
                          + " gate",
                      waited)));
    } else {
      stats.timeout.incrementAndGet();
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⚒️  slot %d: pending block %d timed out after %d ms, forging on tip %d",
              leaderSlot, target, waited, blockNo(cur)));
    }
    return new Outcome(cur, false);
  }
}
