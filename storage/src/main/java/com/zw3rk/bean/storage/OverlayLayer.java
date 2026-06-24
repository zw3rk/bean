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

/**
 * An immutable layer of UTxO diffs at one slot — the per-version overlay of an L2 {@link
 * LedgerHandle} (ADR-0023). A key maps to {@link UtxoLookup.Present} (a created output) or {@link
 * UtxoLookup.Tombstone} (a spend); a key <i>absent</i> from this layer means "unchanged here —
 * consult the parent layer, then the settled backing". Immutable: a fork is a shared reference (no
 * copy), and dead layers are GC-reclaimed.
 *
 * <p>Reads walk the {@link #parent} chain newest→oldest, so a deep volatile window is O(layers).
 * The layer count is bounded by the rollback window k — older layers fold into runs at the L2
 * anchor/flush — and the hot path can later swap this chain for a structurally-shared persistent
 * map without changing the {@link LedgerHandle} API.
 */
final class OverlayLayer {

  private final OverlayLayer parent; // null ⇒ anchored directly on the settled backing
  private final long slot;
  private final Map<UtxoKey, UtxoLookup> diffs; // immutable; values are Present | Tombstone

  OverlayLayer(OverlayLayer parent, long slot, Map<UtxoKey, UtxoLookup> diffs) {
    this.parent = parent;
    this.slot = slot;
    this.diffs = Map.copyOf(diffs); // immutable snapshot; rejects nulls
  }

  OverlayLayer parent() {
    return parent;
  }

  long slot() {
    return slot;
  }

  Map<UtxoKey, UtxoLookup> diffs() {
    return diffs;
  }

  /**
   * This layer's verdict for {@code key}: its {@link UtxoLookup.Present}/{@link
   * UtxoLookup.Tombstone} if it was changed here, else {@link UtxoLookup#ABSENT} ("not here — keep
   * looking").
   */
  UtxoLookup lookup(UtxoKey key) {
    UtxoLookup r = diffs.get(key);
    return r == null ? UtxoLookup.ABSENT : r;
  }
}
