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
package com.zw3rk.bean.network.mux;

import java.util.concurrent.atomic.AtomicLong;

/**
 * The bytes the chain has freshly announced to this node: one monotone counter the egress credit
 * buckets refill from (κ = 3/2 of it), mirroring ouroboros-consensus's {@code LeiosFreshBytes}
 * ({@code ouroboros-consensus/src/ouroboros-consensus/LeiosFreshBytes.hs} at {@code 2416493b}).
 *
 * <p>Two things add to it, each once and only while fresh:
 *
 * <ul>
 *   <li>an adopted block, by its size plus the size of the EB its header announces, if any ({@link
 *       #addAdopted}): keyed by slot, so a block re-adopted after a rollback, or a fork's block at
 *       or below a slot already considered, is not counted again (it only ever undercounts);
 *   <li>an EB's closure, the sum of its transaction sizes, when its body is first held ({@link
 *       #addClosure}); a self-forged EB is fresh by construction.
 * </ul>
 *
 * Fresh means at most {@link #WINDOW_MILLIS} (300 s, {@code maxAnnouncementAgeSend}) after the
 * slot's wall-clock onset; older blocks are catch-up and refill nothing. The counter starts at zero
 * with the chain tip at boot, so a restart refills nothing.
 *
 * <p>It also holds the current {@code freshMax} (block body + EB body + EB closure at their
 * protocol-parameter maxima, {@code praosFreshMaxBytes}), which sizes the buckets.
 */
public final class EgressFresh {

  /** {@code maxAnnouncementAgeSend = 300} s (LeiosDemoLogic.hs:2318-2319). */
  public static final long WINDOW_MILLIS = 300_000L;

  private final AtomicLong bytes = new AtomicLong();
  private long lastSlot;
  private volatile long freshMax;

  /**
   * @param tipSlot the newest slot already considered: only later blocks count ({@code -1}: none
   *     yet; the boot wiring raises it to the chain tip with {@link #considerUpTo} before the first
   *     adopted block, so a restart refills nothing)
   * @param freshMax the initial {@code freshMax}
   */
  public EgressFresh(long tipSlot, long freshMax) {
    this.lastSlot = tipSlot;
    this.freshMax = freshMax;
  }

  /**
   * Treat every slot up to {@code slot} as already considered (the chain tip at boot): blocks at or
   * below it, a replay of the local chain included, refill nothing. Never lowers the mark.
   */
  public synchronized void considerUpTo(long slot) {
    lastSlot = Math.max(lastSlot, slot);
  }

  /** The count now. */
  public long bytes() {
    return bytes.get();
  }

  /** The most one announcement can carry under the current parameters. */
  public long freshMax() {
    return freshMax;
  }

  /** Follow a parameter change (recomputed when the ledger tip moves). */
  public void setFreshMax(long max) {
    this.freshMax = Math.max(0L, max);
  }

  /**
   * An adopted block at {@code slot}, {@code ageMillis} after its slot's onset, carrying {@code
   * blockBytes} plus an announced EB of {@code announcedEbBytes} (0 if none). Returns the bytes
   * added (0 if stale or already considered).
   */
  public synchronized long addAdopted(
      long slot, long ageMillis, long blockBytes, long announcedEbBytes) {
    if (slot <= lastSlot) {
      return 0;
    }
    lastSlot = slot;
    if (ageMillis > WINDOW_MILLIS) {
      return 0;
    }
    long n = Math.max(0L, blockBytes) + Math.max(0L, announcedEbBytes);
    if (n > 0) {
      bytes.addAndGet(n);
    }
    return n;
  }

  /**
   * An EB closure first held: {@code closureBytes} (the sum of its tx sizes), fresh if its
   * announcement is within the window ({@code ageMillis}, ignored when {@code forged}). Returns the
   * bytes added.
   */
  public long addClosure(long closureBytes, long ageMillis, boolean forged) {
    if (closureBytes <= 0 || (!forged && ageMillis > WINDOW_MILLIS)) {
      return 0;
    }
    bytes.addAndGet(closureBytes);
    return closureBytes;
  }
}
