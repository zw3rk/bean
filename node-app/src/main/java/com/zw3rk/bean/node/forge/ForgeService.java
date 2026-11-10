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
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.function.LongFunction;
import java.util.function.Supplier;

/**
 * Drives the {@link ForgeLoop} from wall-clock time. Each {@link #tick} reads the current slot from
 * the {@link SlotClock} and forges it <strong>at most once</strong>: re-ticking within the same
 * slot does nothing (a second forge would wrongly append a second block at that slot), and a slot
 * the pool does not lead is still <em>consumed</em> so it is never revisited. Slots only ever
 * advance.
 *
 * <p>The epoch context (the nonce, the pool's relative stake {@code σ}, the active-slot coefficient
 * {@code f}) is passed in per tick rather than held here, so tracking epoch transitions —
 * refreshing the nonce from the header state and the stake from the ledger snapshot — stays the
 * caller's concern. A real-time runner is then just: each slot, fetch the current context and
 * {@code tick}; sleep until {@link SlotClock#startOf} the next slot. Reading time through an
 * injected {@link Clock} keeps the decision deterministic under test.
 *
 * <p>Single-owner (the node's forge thread); {@code lastSlot} is its only state.
 */
public final class ForgeService {

  private static final System.Logger LOG = System.getLogger(ForgeService.class.getName());

  private final ForgeLoop loop;
  private final SlotClock slotClock;
  private final LongFunction<List<RawTx>> pendingTxs;
  // #104: whether a detected leap is LOGGED here. The standalone single-pool runner logs its own
  // leaps (true). The consolidated multi-pool runner drives every pool from ONE shared thread and
  // logs the leap once at the loop level, so each per-pool service is built with logLeaps=false to
  // avoid N duplicate lines — but it still COUNTS the leap (skippedSlots), the observable miss.
  private final boolean logLeaps;
  private long lastSlot = -1; // the most recent slot already handled (forged or skipped)
  // #104: slots the loop LEAPED past without ever evaluating leadership. The runner snapshots
  // wall-clock at the top of each iteration and consumes exactly one slot per tick; if an iteration
  // stalls past the next boundary (e.g. a blocking chain-adopt on the forge path), the next tick
  // jumps {@code lastSlot} forward and the intervening slots — possibly an uncontested leader slot
  // —
  // are never evaluated and silently lost. Surfacing it makes such a miss logged + countable.
  private long skippedSlots = 0;

  /** Forge empty blocks (no transaction source). */
  public ForgeService(ForgeLoop loop, SlotClock slotClock) {
    this(loop, slotClock, slot -> List.of());
  }

  /**
   * Forge blocks carrying the transactions {@code pendingTxs} yields. The supplier is consulted
   * afresh each tick, so a runner that drains its mempool once a tx lands in a block (clearing the
   * backing list) naturally forges empty blocks thereafter. The supplier owns mempool semantics
   * (ordering, eviction); this driver only splices whatever it returns.
   */
  public ForgeService(ForgeLoop loop, SlotClock slotClock, Supplier<List<RawTx>> pendingTxs) {
    this(loop, slotClock, slot -> pendingTxs.get(), true);
  }

  public ForgeService(ForgeLoop loop, SlotClock slotClock, LongFunction<List<RawTx>> pendingTxs) {
    this(loop, slotClock, pendingTxs, true);
  }

  /**
   * As above, but with explicit control of leap logging. Pass {@code logLeaps = false} when an
   * outer runner already logs slot leaps for this thread (the consolidated multi-pool producer logs
   * once at the loop level); the service still counts the leap into {@link #skippedSlots()}. (#104)
   */
  public ForgeService(
      ForgeLoop loop, SlotClock slotClock, Supplier<List<RawTx>> pendingTxs, boolean logLeaps) {
    this(loop, slotClock, slot -> pendingTxs.get(), logLeaps);
  }

  public ForgeService(
      ForgeLoop loop, SlotClock slotClock, LongFunction<List<RawTx>> pendingTxs, boolean logLeaps) {
    this.loop = loop;
    this.slotClock = slotClock;
    this.pendingTxs = pendingTxs;
    this.logLeaps = logLeaps;
  }

  /**
   * Forge the current wall-clock slot if it has not been handled yet and the pool leads it. Returns
   * the forged block, or empty when the slot was already handled or not led.
   */
  public Optional<ForgeLoop.Forged> tick(Clock wallClock, byte[] epochNonce, Ratio sigma, Ratio f) {
    long slot = slotClock.currentSlot(wallClock);
    if (slot <= lastSlot) {
      return Optional.empty(); // already handled this slot (or the clock did not advance)
    }
    // #104: a healthy real-time runner ticks every slot (slot == lastSlot + 1). A jump means the
    // loop stalled past one or more boundaries and is about to consume them un-evaluated — if a
    // leader slot is in the gap it is lost with no other trace, so log + count it.
    long leaped = slotsLeaped(lastSlot, slot);
    if (leaped > 0) {
      skippedSlots += leaped; // counted regardless of logging — the observable miss signal
      if (logLeaps) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "⚠ forge loop leaped %d→%d — %d slot(s) [%d..%d] never evaluated (an uncontested"
                    + " leader"
                    + " slot in this gap is silently lost; #104)",
                lastSlot, slot, leaped, lastSlot + 1, slot - 1));
      }
    }
    lastSlot = slot;
    // #141 (P0.3): hand the body as a LAZY supplier, not an eager snapshot. forgeSlot evaluates it
    // only after the leadership (+KES+gate) checks pass, so a non-leader slot never materialises a
    // block body (nor triggers the mempool-snapshot side effects the supplier carries). Byte-
    // identical to eager evaluation on a leader slot; only WHEN the snapshot is taken changes.
    return loop.forgeSlot(slot, epochNonce, sigma, f, () -> pendingTxs.apply(slot));
  }

  /**
   * How many slots a tick at {@code slot} leaped past {@code lastSlot} without evaluating — i.e.
   * the count of slots strictly between them. Zero for a healthy one-slot advance, a non-advance,
   * or the very first tick ({@code lastSlot < 0}). Pure, so the leap arithmetic is unit-testable
   * without a real forge. (#104)
   */
  public static long slotsLeaped(long lastSlot, long slot) {
    return (lastSlot >= 0 && slot > lastSlot + 1) ? (slot - lastSlot - 1) : 0;
  }

  /** The most recent slot this service has handled, or {@code -1} before the first tick. */
  public long lastSlot() {
    return lastSlot;
  }

  /**
   * Total slots this service was NOT ticked for (see {@link #tick}): the gap between consecutive
   * ticks. On the schedule-driven production path a per-pool service is ticked only on that pool's
   * elected slots, so this counts the non-elected slots between them as well; it is NOT a stall or
   * missed-leader signal there. The loop-level leap signal is {@code forge-loop-health.csv}. It
   * stays 0 only when the service is ticked every slot (ZD178).
   */
  public long skippedSlots() {
    return skippedSlots;
  }
}
