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

import java.util.Map;
import java.util.Optional;

/**
 * An L2 versioned ledger handle (ADR-0023): an immutable chain of {@link OverlayLayer} diffs over
 * the shared, settled {@link LsmUtxoStore} backing. A read walks the volatile layers newest→oldest,
 * then falls through to the settled runs.
 *
 * <p>The handle is <b>immutable</b>: {@link #apply} yields a new successor that shares the parent
 * chain, so a "duplicate" (a fork) is simply <b>retaining the reference</b> — O(1), no copy — and
 * two successors of the same handle diverge independently while sharing their common prefix. This
 * is cardano-node V2's {@code LedgerTablesHandle.duplicate} model, made purely functional by
 * immutability plus bean's byte-leaf, settled-is-stable invariants: settled data (≥k deep) is never
 * rolled back, so every fork agrees on it and reads the <i>current</i> {@code LsmUtxoStore} runs
 * (compaction is data-transparent); only the volatile (&lt;k) layers are per-handle.
 */
public final class LedgerHandle {

  private final OverlayLayer
      head; // null ⇒ no volatile layers; reads go straight to the settled runs
  private final LsmUtxoStore settled;

  private LedgerHandle(OverlayLayer head, LsmUtxoStore settled) {
    this.head = head;
    this.settled = settled;
  }

  /** The base handle: no volatile layers, reading straight from the settled backing. */
  public static LedgerHandle base(LsmUtxoStore settled) {
    return new LedgerHandle(null, settled);
  }

  /**
   * A successor handle with {@code diffs} (a block's created={@code Present} / spent={@code
   * Tombstone} changes) applied as a new layer at {@code slot}. O(diffs); the parent chain is
   * shared, so the receiver is unchanged and remains a valid fork point.
   */
  public LedgerHandle apply(Map<UtxoKey, UtxoLookup> diffs, long slot) {
    return new LedgerHandle(new OverlayLayer(head, slot, diffs), settled);
  }

  /**
   * The 3-state lookup at {@code (txId, ix)}: the newest volatile layer that touched the key wins
   * ({@link UtxoLookup.Present} or {@link UtxoLookup.Tombstone}); on fall-through it consults the
   * shared settled runs.
   */
  public UtxoLookup lookup(byte[] txId, long ix) {
    UtxoKey key = new UtxoKey(txId, ix);
    for (OverlayLayer l = head; l != null; l = l.parent()) {
      UtxoLookup r = l.lookup(key);
      if (!(r instanceof UtxoLookup.Absent)) {
        return r; // a Present/Tombstone in the volatile window wins over the settled backing
      }
    }
    return settled.lookup(txId, ix);
  }

  /** The live value at {@code (txId, ix)}, or empty if spent (tombstoned) or absent. */
  public Optional<byte[]> get(byte[] txId, long ix) {
    return lookup(txId, ix) instanceof UtxoLookup.Present p
        ? Optional.of(p.value())
        : Optional.empty();
  }

  /** The number of volatile layers above the settled backing (the fork-window depth). */
  public int depth() {
    int d = 0;
    for (OverlayLayer l = head; l != null; l = l.parent()) {
      d++;
    }
    return d;
  }

  /** The slot this handle is current at — its newest layer's slot, or the settled tip if none. */
  public long slot() {
    return head != null ? head.slot() : settled.highestFlushedSlot();
  }

  /** The head layer (package-internal — the L2.2 anchor/flush folds the settled prefix). */
  OverlayLayer head() {
    return head;
  }

  /** The shared settled backing. */
  LsmUtxoStore settled() {
    return settled;
  }
}
