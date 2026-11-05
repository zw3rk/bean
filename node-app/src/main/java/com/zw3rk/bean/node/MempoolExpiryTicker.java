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
package com.zw3rk.bean.node;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.NodeFatal;
import java.util.function.BooleanSupplier;

/**
 * The slot tick of the prompt TTL eviction (owner decision 2026-11-02). Every admission already
 * removes the held txs whose {@code invalid_hereafter} the wall clock has passed ({@link
 * Mempool#evictExpired}); this tick does the same when no admission arrives, so the node stops
 * holding and diffusing a dead tx within a slot of its expiry instead of at the next adoption.
 *
 * <p>One daemon platform thread, one {@link Mempool#evictExpired} call per slot. That call takes
 * the mempool monitor like every other mutator and is O(1) when nothing has expired.
 *
 * <p><b>Inert on every boot since OWNER 2026-11-02 ("align to tip+1").</b> It needs a wired wall
 * clock, and no boot wires one any more: cardano-node's mempool judges validity at the successor of
 * its tip and never reads the clock (ouroboros-consensus {@code 2416493b}, {@code
 * Mempool/Impl/Common.hs} {@code tickLedgerState}). The judged slot then moves only with an adopted
 * block, whose prune and revalidate remove the same txs, so the mempool gates the whole prompt
 * eviction off (admissions and this tick): evicting in the window between the slot advance and the
 * prune could take a folded-but-not-yet-drained tx out of the re-admit buffer. An expired tx leaves
 * at the next adopted block, as upstream. Without a clock the thread is not started; the boot line
 * says so. Kept, not deleted, until the owner removes it.
 *
 * <p>Kill switch: {@code -Dcardano.bean.mempool.evictExpiredPromptly=false} turns off the admission
 * check and this tick together. With {@code -Dcardano.bean.mempool.reconcileTimers=true} the tick
 * logs the eviction counters once a minute when they moved.
 */
final class MempoolExpiryTicker {

  private static final System.Logger LOG = System.getLogger(MempoolExpiryTicker.class.getName());

  /** One slot on every network bean follows. */
  static final long TICK_MILLIS = 1_000L;

  /** Ticks between two {@code [reconcile-timer]} counter lines. */
  private static final int SUMMARY_EVERY_TICKS = 60;

  private MempoolExpiryTicker() {}

  /** Start the production tick; logs the switch once. Returns the thread, or null when off. */
  static Thread start(Mempool mempool, BooleanSupplier running) {
    LOG.log(
        System.Logger.Level.INFO,
        "mempool: prompt expiry eviction "
            + (Mempool.EVICT_EXPIRED_PROMPTLY_DEFAULT ? "ON" : "OFF")
            + " (-D"
            + Mempool.EVICT_EXPIRED_PROMPTLY_PROP
            + "="
            + Mempool.EVICT_EXPIRED_PROMPTLY_DEFAULT
            + ", tick "
            + TICK_MILLIS
            + " ms, wall clock "
            + (mempool != null && mempool.wallClockWired()
                ? "wired"
                : "not wired: inert, validity follows the tip (tip+1) like upstream; an expired tx"
                    + " leaves at the next adopted block")
            + ")");
    if (mempool == null || !Mempool.EVICT_EXPIRED_PROMPTLY_DEFAULT || !mempool.wallClockWired()) {
      return null;
    }
    return start(mempool, running, TICK_MILLIS);
  }

  /** {@link #start(Mempool, BooleanSupplier)} with an explicit period (tests). */
  static Thread start(Mempool mempool, BooleanSupplier running, long tickMillis) {
    return Thread.ofPlatform()
        .daemon(true)
        .name("mempool-expiry")
        // WS78: node-wide. tickOnce handles a failed eviction; anything else halts the node.
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .start(
            () -> {
              String lastSummary = "";
              int ticks = 0;
              FailureLog failures = new FailureLog(FAILURE_LOG_INTERVAL_NANOS);
              while (running.getAsBoolean()) {
                try {
                  Thread.sleep(tickMillis);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                tickOnce(mempool, failures);
                if (AdoptionPhaseTimers.ENABLED && ++ticks % SUMMARY_EVERY_TICKS == 0) {
                  String summary = mempool.expiryEvictionSummary();
                  if (!summary.equals(lastSummary)) {
                    lastSummary = summary;
                    LOG.log(
                        System.Logger.Level.INFO,
                        "[reconcile-timer] mempool expiry eviction " + summary);
                  }
                }
              }
            });
  }

  /** The shortest gap between two tick-failure WARNING lines. */
  static final long FAILURE_LOG_INTERVAL_NANOS = 60_000_000_000L;

  /**
   * One tick. A failed eviction leaves the held set to the next revalidate, exactly as before the
   * fix, so it is logged (through {@code failures}, throttled) and the tick goes on; it must not
   * halt the node.
   */
  static int tickOnce(Mempool mempool, FailureLog failures) {
    try {
      return mempool.evictExpired();
    } catch (RuntimeException e) {
      String line = failures.record(System.nanoTime(), e);
      if (line != null) {
        LOG.log(System.Logger.Level.WARNING, line);
      }
      return 0;
    }
  }

  /**
   * Throttle for the tick-failure WARNING: the first failure is logged, then at most one line per
   * interval, carrying how many failures it suppressed in between. Owned by one tick thread.
   */
  static final class FailureLog {
    private final long intervalNanos;
    private boolean logged;
    private long lastNanos;
    private long suppressed;

    FailureLog(long intervalNanos) {
      this.intervalNanos = intervalNanos;
    }

    /** The line to log for this failure at {@code nowNanos}, or {@code null} to suppress it. */
    String record(long nowNanos, RuntimeException failure) {
      if (logged && nowNanos - lastNanos < intervalNanos) {
        suppressed++;
        return null;
      }
      String line =
          "mempool: expiry eviction tick failed: "
              + failure
              + (suppressed > 0 ? " (" + suppressed + " more failures suppressed since)" : "");
      logged = true;
      lastNanos = nowNanos;
      suppressed = 0;
      return line;
    }
  }
}
