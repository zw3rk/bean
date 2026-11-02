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
 * the mempool monitor like every other mutator and is O(1) when nothing has expired. Without a
 * wired wall clock (mainnet's tip-slot fallback) the effective slot only moves with an adopted
 * block, whose revalidate already drops what expired, so the tick then finds nothing to do.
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
            + " ms)");
    if (mempool == null || !Mempool.EVICT_EXPIRED_PROMPTLY_DEFAULT) {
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
              while (running.getAsBoolean()) {
                try {
                  Thread.sleep(tickMillis);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                tickOnce(mempool);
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

  /**
   * One tick. A failed eviction leaves the held set to the next revalidate, exactly as before the
   * fix, so it is logged and the tick goes on; it must not halt the node.
   */
  static int tickOnce(Mempool mempool) {
    try {
      return mempool.evictExpired();
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "mempool: expiry eviction tick failed: " + e);
      return 0;
    }
  }
}
