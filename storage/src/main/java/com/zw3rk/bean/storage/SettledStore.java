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
package com.zw3rk.bean.storage;

import java.io.IOException;
import java.util.Map;

/**
 * The settled UTxO backing a {@link LedgerHandle} reads through and folds into (ADR-0023, L2.3). It
 * declares <em>exactly</em> the operations a handle uses on its settled tail:
 *
 * <ul>
 *   <li>{@link #lookup} — the 3-state read on fall-through past the volatile layers;
 *   <li>{@link #put}/{@link #delete} — the writes {@link LedgerHandle#foldThrough} settles a folded
 *       layer's diffs with;
 *   <li>{@link #flush} — durably seal the just-folded writes into a settled run;
 *   <li>{@link #highestFlushedSlot} — the settled tip a base handle reports as its current slot.
 * </ul>
 *
 * <p>This seam lets a handle fall through to <b>either</b> a bare {@link LsmUtxoStore} (it already
 * provides these methods, so it implements this interface directly) <b>or</b> {@code
 * SnapshotUtxoLsm}'s settled store — the immutable snapshot base plus the LSM overlay's settled
 * runs, which is the real two-layer settled state in the node. The handle holds a {@code
 * SettledStore} and never sees which it is, so base+overlay fall-through is transparent to the L2
 * chain.
 */
public interface SettledStore {

  /**
   * The 3-state lookup at {@code (txId, ix)} across the whole settled backing: {@link
   * UtxoLookup.Present}, {@link UtxoLookup.Tombstone} (spent here), or {@link UtxoLookup.Absent}
   * (not in this backing at all).
   */
  UtxoLookup lookup(byte[] txId, long ix);

  /** Record the present value at {@code (txId, ix)} produced at {@code slot}. Single writer. */
  void put(byte[] txId, long ix, byte[] value, long slot);

  /** Spend {@code (txId, ix)} at {@code slot}. Single writer. */
  void delete(byte[] txId, long ix, long slot);

  /**
   * Durably seal every settled write produced at or before {@code slot} into the backing. Returns
   * the new run for a single-store backing, or {@code null} when nothing was settled; the {@link
   * LedgerHandle#foldThrough} caller discards it.
   */
  UtxoRun flush(long slot) throws IOException;

  /** The highest settled slot folded into the backing — a base handle's current slot. */
  long highestFlushedSlot();

  // ------------------------------------------------------------ HC21 fold observer

  /**
   * HC21 fold observer, step 1 of 3: a {@link LedgerHandle#foldThrough} is about to settle its
   * layers at or below {@code settledSlot} into this backing. The answer is the <em>watch
   * floor</em>: the fold reports, in {@link #beforeFoldWrites}, every key it writes whose winning
   * layer (the newest folded layer that touched the key) lies above that slot. The default, {@link
   * Long#MAX_VALUE}, asks for nothing, so a fold nobody observes does no extra work. Every call is
   * paired with one {@link #endFold}, also when the fold fails.
   */
  default long beginFold(long settledSlot) {
    return Long.MAX_VALUE;
  }

  /**
   * HC21 fold observer, step 2 of 3: called once, before the fold's first {@link #put}/{@link
   * #delete}, with every key the fold is about to write whose winning layer lies above the watch
   * floor {@link #beginFold} returned, mapped to that layer's slot. Not called when there is no
   * such key. The store is still unchanged by this fold when it runs, so an observer can read the
   * pre-write values through {@link #lookup}.
   */
  default void beforeFoldWrites(long settledSlot, Map<UtxoKey, Long> sourceSlots) {}

  /**
   * HC21 fold observer, step 3 of 3: the fold begun by {@link #beginFold} has written and flushed
   * (or failed part-way; {@link #highestFlushedSlot} then tells how far it got).
   */
  default void endFold(long settledSlot) {}
}
