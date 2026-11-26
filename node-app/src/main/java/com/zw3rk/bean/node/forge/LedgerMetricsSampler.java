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

import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.node.LocliTraceHookup;
import com.zw3rk.bean.observability.trace.TraceEvent;
import com.zw3rk.bean.observability.trace.TraceEvents;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * The {@code LedgerMetrics} trace (upstream's {@code startLedgerMetricsTracer}, exact port of its
 * go-loop): one daemon virtual thread per PRODUCER node that waits for the wall-clock slot to
 * change, sleeps 700 ms past the new slot's start, and samples the live ledger and chain with the
 * observed slot. Relays install no sampler — upstream's relay frequency is 0. One line per
 * observed slot change; a stalled machine skips slots exactly like upstream (the pre-delay slot
 * becomes the new baseline).
 *
 * <p>Values (see {@code round7/trace-definitions.md} for the upstream sources):
 *
 * <ul>
 *   <li>{@code slot} — the observed slot.
 *   <li>{@code utxoSize} — {@link Mempool#validationBaseSize}, the EXACT tip UTxO entry count (F2:
 *       the live store maintains it; -1 — relaxed mempool, no tip UTxO — omits the line).
 *   <li>{@code delegMapSize} — {@link LedgerStateTracker#delegationCount}, the count of
 *       currently-delegated stake credentials (upstream's per-pool delegator sum).
 *   <li>{@code chainDensity} — {@link #chainDensity}, upstream's fragment density over the
 *       current chain from its anchor.
 * </ul>
 */
public final class LedgerMetricsSampler {

  /** Delay past the slot's start before sampling (upstream's Note [Interval]: 0.7 * slot). */
  static final long SAMPLE_DELAY_MILLIS = 700L;

  /** Poll cadence while waiting for the slot to advance. */
  static final long SLOT_POLL_MILLIS = 100L;

  private LedgerMetricsSampler() {}

  /**
   * Upstream's {@code fragmentChainDensity} over the bean chain: {@code blockD / slotD}, {@code 0}
   * when {@code slotD <= 0}. {@code tip} is the chain tip, {@code oldest} its oldest retained
   * block (defaults to block 1 on an empty chain, mirroring upstream's empty-fragment rule), and
   * {@code anchorSlot} the chain anchor's slot (0 for a genesis-anchored chain). Bean has no
   * Byron EBB, and its block 0 is a real forged block, so there is no EBB carve-out: a 1-block
   * bean chain
   * reads 0 exactly like upstream's 1-block chain (both exclude the oldest block).
   */
  public static double chainDensity(
      Optional<StoredBlock> tip, Optional<StoredBlock> oldest, long anchorSlot) {
    long tipBlockNo = tip.map(StoredBlock::blockNo).orElse(1L);
    long tipSlot = tip.map(StoredBlock::slotNo).orElse(0L);
    long oldestBlockNo = oldest.map(StoredBlock::blockNo).orElse(1L);
    long slotD = tipSlot - anchorSlot;
    if (slotD <= 0) {
      return 0.0;
    }
    long blockD = tipBlockNo - oldestBlockNo;
    return (double) blockD / (double) slotD;
  }

  /**
   * Start the sampler thread. The thread is a daemon and exits when {@code running} goes false;
   * an unhandled failure halts the node (WS78). Null collaborators (tests, relay paths) start
   * nothing.
   */
  public static void start(
      SlotClock slotClock,
      ChainDb chainDb,
      Mempool mempool,
      LedgerStateTracker tracker,
      BooleanSupplier running) {
    if (slotClock == null || chainDb == null || mempool == null || tracker == null) {
      return;
    }
    BooleanSupplier live = running == null ? () -> true : running;
    Thread.ofVirtual()
        .name("ledger-metrics")
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .start(() -> run(slotClock, chainDb, mempool, tracker, live));
  }

  static void run(
      SlotClock slotClock,
      ChainDb chainDb,
      Mempool mempool,
      LedgerStateTracker tracker,
      BooleanSupplier running) {
    long prev = -1L;
    while (running.getAsBoolean()) {
      long slot = awaitSlotChange(slotClock, prev);
      if (!running.getAsBoolean()) {
        return;
      }
      sleepUntil(slotClock.startOf(slot).plusMillis(SAMPLE_DELAY_MILLIS));
      if (!running.getAsBoolean()) {
        return;
      }
      emit(slotClock, chainDb, mempool, tracker, slot);
      prev = slot;
    }
  }

  /** Block until the wall-clock slot differs from {@code prev} (upstream's waitForDifferentSlot). */
  static long awaitSlotChange(SlotClock slotClock, long prev) {
    while (true) {
      long slot = slotClock.currentSlot(Clock.systemUTC());
      if (slot != prev) {
        return slot;
      }
      try {
        Thread.sleep(SLOT_POLL_MILLIS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return slotClock.currentSlot(Clock.systemUTC());
      }
    }
  }

  static void sleepUntil(java.time.Instant target) {
    while (true) {
      long millis = Duration.between(java.time.Instant.now(), target).toMillis();
      if (millis <= 0) {
        return;
      }
      try {
        Thread.sleep(Math.min(millis, SLOT_POLL_MILLIS));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /**
   * One sample. The event supplier runs only when the trace is installed, so with the trace off
   * this costs exactly the hookup's volatile read. F2: re-enabled — {@code utxoSize} is the
   * maintained exact tip count, and {@link #sampleOrNull} still omits the line when the mempool
   * names no tip UTxO rather than guessing.
   */
  static void emit(
      SlotClock slotClock,
      ChainDb chainDb,
      Mempool mempool,
      LedgerStateTracker tracker,
      long slot) {
    LocliTraceHookup.emit(() -> sampleOrNull(chainDb, mempool, tracker, slot));
  }

  /**
   * The live reads for one sample. Runs inside the hookup's emit guard, never on a trace-off node:
   * {@link Mempool#validationBaseSize}, {@link ChainDb#firstBlock} and {@link
   * LedgerStateTracker#delegationCount} each take the corresponding monitor. Returns {@code null}
   * when the UTxO count is unknown (relaxed mempool, no tip UTxO) — the line is omitted rather than
   * guessed.
   *
   * <p>F2: {@code validationBaseSize} is now the maintained exact tip count ({@code
   * SnapshotUtxoLsm.liveUtxoCount}, updated by every apply/rollback/restore, re-seeded on
   * restart/reset — but only when the trace is installed at boot; the boot gates the counter
   * and the sampler start independently requires the install, so this sample always reads a
   * maintained count, never the trace-off fallback) — the round-7 re-enable condition.
   * Upstream's {@code utxoSize} is the exact ledger-table size; the maintained counter is its
   * equivalent here (see {@code round7/trace-definitions.md}).
   */
  static TraceEvent sampleOrNull(
      ChainDb chainDb, Mempool mempool, LedgerStateTracker tracker, long slot) {
    int utxoSize = mempool.validationBaseSize();
    if (utxoSize < 0) {
      return null;
    }
    Optional<StoredBlock> tip = chainDb.tip();
    Optional<StoredBlock> oldest = chainDb.firstBlock();
    long anchorSlot = chainDb.storeAnchor().map(p -> p.slotNo()).orElse(0L);
    double density = chainDensity(tip, oldest, anchorSlot);
    int delegMapSize = tracker.delegationCount();
    return TraceEvents.ledgerMetrics(slot, utxoSize, density, delegMapSize);
  }
}
