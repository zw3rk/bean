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
package com.zw3rk.bean.consensus.utxo;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * HC21: the open {@link UtxoPin}s of one {@link SnapshotUtxoLsm} and their per-pin undo logs.
 *
 * <p><b>Threshold.</b> Each pin has a threshold T: its own slot while its point is on the chain the
 * store settles, and the fork point's slot once a rollback or realign cuts the chain below it
 * ({@link #lowerThresholds}). T only falls. Every settled write is for some block; a write for a
 * block at or below T is one of the pin's own blocks (the pin's chain and the settled chain agree
 * up to T), so the pin's handle layers or the settled store already answer it correctly. A write
 * for a block above T is not the pin's, and must not reach it.
 *
 * <p><b>Undo log.</b> Before a fold's first write ({@link #beforeFoldWrites}), for every key it is
 * about to write from a block above a pin's T that the pin's log does not hold yet, the registry
 * records the pin's own answer for that key at that moment — its handle layers above {@code min(T,
 * frontier)}, else the still-unchanged settled value — as the bytes of the live output or {@link
 * SettledUtxoPin#NOT_LIVE}. First touch wins; later folds never overwrite an entry. A pin then
 * reads log first, then its handle (layers, then the settled store). The log holds the pin's exact
 * answer, so it may be consulted before the layers.
 *
 * <p><b>Re-anchor.</b> After each fold ({@link #endFold}) a pin drops its handle layers at or below
 * {@code min(T, frontier)}: the settled store holds those blocks, and every later change to their
 * keys from a block above T is in the log. A pin the frontier has passed on its own chain then
 * holds no layers at all; an orphaned one holds only its own branch above the fork point.
 *
 * <p><b>Cost.</b> Nothing at all while no pin has T below the folded slot: {@link #beginFold}
 * returns {@link Long#MAX_VALUE} and the fold builds no source-slot map. A pin costs its log (the
 * distinct keys settled from blocks above T since it was taken) plus the layers above {@code min(T,
 * frontier)}; closing it drops both.
 *
 * <p><b>Locking.</b> One monitor guards the pin list, the thresholds and the fold window; it is the
 * innermost lock (taken under the sink's and this store's monitors, never the other way round) and
 * nothing inside it blocks. Readers never take it (see {@link SettledUtxoPin}). Pin registration
 * refuses a point a running fold has already passed, so a pin never misses a write.
 */
final class UtxoPinRegistry {

  private static final long NO_FOLD = Long.MIN_VALUE;

  /** The store's settled backing: the frontier and the pre-write values a prior is read from. */
  private final SettledStore settled;

  private final Object lock = new Object();

  /** Open pins; guarded by {@link #lock}. */
  private final List<SettledUtxoPin> pins = new ArrayList<>();

  /** The slot a running fold settles to, or {@link #NO_FOLD}; guarded by {@link #lock}. */
  private long foldSlot = NO_FOLD;

  /** The flushed frontier when the running fold began; guarded by {@link #lock}. */
  private long frontierBeforeFold;

  /** Lock-free fast path for {@link #settledWriteOutsideFold}: any pins open, a fold running. */
  private volatile boolean anyPins;

  private volatile boolean folding;

  /** Cumulative (pin, key) pairs examined for logging: the "no pin, no log work" witness. */
  private final AtomicLong keysExamined = new AtomicLong();

  UtxoPinRegistry(SettledStore settled) {
    this.settled = settled;
  }

  /**
   * Register a pin at {@code point} over {@code handle} with threshold {@code point.slot()}, or
   * empty when the settled store already holds writes above the point (the frontier or a running
   * fold is past it), which the new pin's log could not have seen.
   */
  Optional<UtxoPin> register(SnapshotUtxoLsm owner, LedgerPoint point, LedgerHandle handle) {
    synchronized (lock) {
      if (settled.highestFlushedSlot() > point.slot()
          || (foldSlot != NO_FOLD && foldSlot > point.slot())) {
        return Optional.empty();
      }
      SettledUtxoPin pin = new SettledUtxoPin(owner, this, point, handle);
      pins.add(pin);
      anyPins = true;
      return Optional.of(pin);
    }
  }

  /** Fold step 1: the watch floor, the lowest T below {@code slot}, or MAX_VALUE for none. */
  long beginFold(long slot) {
    synchronized (lock) {
      foldSlot = slot;
      folding = true;
      frontierBeforeFold = settled.highestFlushedSlot();
      long floor = Long.MAX_VALUE;
      for (SettledUtxoPin pin : pins) {
        if (pin.threshold() < slot) {
          floor = Math.min(floor, pin.threshold());
        }
      }
      return floor;
    }
  }

  /** Fold step 2: record the priors of every pin the fold reaches, before the first write. */
  void beforeFoldWrites(long slot, Map<UtxoKey, Long> sourceSlots) {
    synchronized (lock) {
      for (SettledUtxoPin pin : pins) {
        long threshold = pin.threshold();
        if (threshold >= slot) {
          continue;
        }
        // Layers at or below min(T, frontier) are already in the settled store, and every later
        // change to their keys from a block above T is in the log; only the layers above it, then
        // the (still unchanged) settled store, give the pin's answer for a key not yet logged.
        long walkFloor = Math.min(threshold, frontierBeforeFold);
        LedgerHandle handle = pin.handle();
        boolean added = false;
        for (Map.Entry<UtxoKey, Long> e : sourceSlots.entrySet()) {
          keysExamined.incrementAndGet();
          UtxoKey key = e.getKey();
          if (e.getValue() <= threshold || pin.logged(key)) {
            continue; // the pin's own block, or first touch already recorded
          }
          UtxoLookup prior = handle.lookupLayersAbove(key, walkFloor);
          if (prior instanceof UtxoLookup.Absent) {
            prior = settled.lookup(key.txIdReadOnly(), key.ix());
          }
          pin.record(key, prior instanceof UtxoLookup.Present p ? p.value() : null);
          added = true;
        }
        if (added) {
          pin.logGrew(); // after every entry, before any write
        }
      }
    }
  }

  /** Fold step 3: close the fold window and re-anchor every pin past what is now settled. */
  void endFold(long slot) {
    synchronized (lock) {
      foldSlot = NO_FOLD;
      folding = false;
      long frontier = settled.highestFlushedSlot();
      for (SettledUtxoPin pin : pins) {
        pin.reanchor(Math.min(pin.threshold(), frontier));
      }
    }
  }

  /**
   * The selected chain was cut back to {@code forkPoint}: every pin above it (a later slot, or the
   * same slot and another block) is off the chain the store settles from now on.
   */
  void lowerThresholds(LedgerPoint forkPoint) {
    synchronized (lock) {
      for (SettledUtxoPin pin : pins) {
        LedgerPoint p = pin.point();
        boolean above =
            p.slot() > forkPoint.slot() || (p.slot() == forkPoint.slot() && !p.equals(forkPoint));
        if (above && forkPoint.slot() < pin.threshold()) {
          pin.lowerThreshold(forkPoint.slot());
        }
      }
    }
  }

  /**
   * A settled write that did not come through a fold ({@link SettledStore#put}/{@code delete} with
   * no fold running): the registry cannot attribute it to a block, so every open pin is invalidated
   * rather than risk a write it did not log. No production path does this today.
   */
  void settledWriteOutsideFold() {
    if (anyPins && !folding) {
      invalidateAll("a settled write outside a fold");
    }
  }

  /** The store under every pin is being replaced: invalidate and drop them all. */
  void invalidateAll(String why) {
    synchronized (lock) {
      for (SettledUtxoPin pin : pins) {
        pin.invalidate(why);
      }
      pins.clear();
      anyPins = false;
    }
  }

  /** {@code pin} closed: forget it and drop its log and layers. */
  void close(SettledUtxoPin pin) {
    synchronized (lock) {
      pins.remove(pin);
      anyPins = !pins.isEmpty();
    }
  }

  /**
   * HC21 F8.3: run {@code scan} with folds held off. A fold logs its keys under this lock before it
   * writes them and re-anchors the pins under it after, so while {@code scan} runs no pin's log
   * grows and no handle moves (a fold that logged before keeps writing keys already in the log).
   * For the last attempt of a pinned scan that a steady fold kept re-running.
   */
  <T> T holdingFolds(java.util.function.Supplier<T> scan) {
    synchronized (lock) {
      return scan.get();
    }
  }

  int count() {
    synchronized (lock) {
      return pins.size();
    }
  }

  long logEntries() {
    synchronized (lock) {
      long n = 0;
      for (SettledUtxoPin pin : pins) {
        n += pin.logEntries();
      }
      return n;
    }
  }

  long logBytes() {
    synchronized (lock) {
      long n = 0;
      for (SettledUtxoPin pin : pins) {
        n += pin.logBytes();
      }
      return n;
    }
  }

  long keysExamined() {
    return keysExamined.get();
  }
}
