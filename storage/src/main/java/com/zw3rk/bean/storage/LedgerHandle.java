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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * An L2 versioned ledger handle (ADR-0023): an immutable chain of {@link OverlayLayer} diffs over
 * the shared, settled {@link SettledStore} backing. A read walks the volatile layers newest→oldest,
 * then falls through to the settled backing — a bare {@link LsmUtxoStore} or, in the real node,
 * {@code SnapshotUtxoLsm}'s settled store (the immutable snapshot base under the LSM overlay's
 * settled runs).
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
  private final SettledStore settled;

  private LedgerHandle(OverlayLayer head, SettledStore settled) {
    this.head = head;
    this.settled = settled;
  }

  /** The base handle: no volatile layers, reading straight from the settled backing. */
  public static LedgerHandle base(SettledStore settled) {
    return new LedgerHandle(null, settled);
  }

  /**
   * A successor handle with {@code diffs} (a block's created={@code Present} / spent={@code
   * Tombstone} changes) applied as a new layer at {@code slot}. O(diffs); the parent chain is
   * shared, so the receiver is unchanged and remains a valid fork point.
   *
   * <p>Ownership (AD146): the layer keeps the map's {@link UtxoLookup.Present} value arrays by
   * reference (only the map itself is copied). The caller hands them over and must not mutate them
   * afterwards. This is deliberate: a defensive deep copy would cost O(diff bytes) per folded block
   * on the hot path, and no production caller retains them (see {@link UtxoLookup.Present}).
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
    return lookup(new UtxoKey(txId, ix));
  }

  /**
   * The 3-state lookup for an already-built key: the walk borrows the key's bytes (layers never
   * retain lookup keys) and the settled fall-through uses the read-only id without re-cloning it.
   */
  public UtxoLookup lookup(UtxoKey key) {
    for (OverlayLayer l = head; l != null; l = l.parent()) {
      UtxoLookup r = l.lookup(key);
      if (!(r instanceof UtxoLookup.Absent)) {
        return r; // a Present/Tombstone in the volatile window wins over the settled backing
      }
    }
    return settled.lookup(key.txIdReadOnly(), key.ix());
  }

  /**
   * HC21: the verdict of the newest volatile layer above {@code floorSlot} that touched {@code key}
   * ({@link UtxoLookup.Present} or {@link UtxoLookup.Tombstone}), or {@link UtxoLookup#ABSENT} when
   * none did. Never reads the settled backing. Layers are slot-ordered newest→oldest, so the walk
   * stops at the first layer at or below {@code floorSlot}.
   */
  public UtxoLookup lookupLayersAbove(UtxoKey key, long floorSlot) {
    for (OverlayLayer l = head; l != null && l.slot() > floorSlot; l = l.parent()) {
      UtxoLookup r = l.lookup(key);
      if (!(r instanceof UtxoLookup.Absent)) {
        return r;
      }
    }
    return UtxoLookup.ABSENT;
  }

  /** HC21: whether this handle falls through to exactly {@code store} (identity). */
  public boolean readsThrough(SettledStore store) {
    return settled == store;
  }

  /** The live value at {@code (txId, ix)}, or empty if spent (tombstoned) or absent. */
  public Optional<byte[]> get(byte[] txId, long ix) {
    return lookup(txId, ix) instanceof UtxoLookup.Present p
        ? Optional.of(p.value())
        : Optional.empty();
  }

  /**
   * Fold every volatile layer at or below {@code settledSlot} into the shared settled backing
   * (advancing the anchor) and return a re-anchored handle holding only the layers above it
   * (ADR-0023 L2.2). The caller guarantees {@code settledSlot} is ≥k deep — so the folded data is
   * settled (never rolled back) and every fork agrees on it. The dropped layers become unreferenced
   * (GC-reclaimed), so periodic folding keeps the volatile chain bounded over a long run. A layer
   * still above {@code settledSlot} that re-touches a folded key keeps shadowing it (same value),
   * so reads are unchanged. O(folded diffs + surviving layers).
   */
  public LedgerHandle foldThrough(long settledSlot) {
    return foldThrough(settledSlot, new IdentityHashMap<>());
  }

  /**
   * STO5-2: the {@link MultiForkUtxo#foldThrough} overload. The caller settles the selected fork
   * first and re-anchors every sibling through the SAME {@code shared} memo, so surviving layers
   * that were one object before the settle are one object after it — the common-prefix {@code ==}
   * identity {@link MultiForkUtxo#minCommonSettledSlot} reads is preserved across partial settles.
   * A layer's whole ancestry is shared with the layer itself (a fork shares its parent's chain by
   * reference), so rebuilding oldest→newest through the memo is deterministic per old instance.
   */
  LedgerHandle foldThrough(long settledSlot, IdentityHashMap<OverlayLayer, OverlayLayer> shared) {
    List<OverlayLayer> survivors = new ArrayList<>(); // newest→oldest
    List<OverlayLayer> settling = new ArrayList<>(); // newest→oldest
    for (OverlayLayer l = head; l != null; l = l.parent()) {
      (l.slot() > settledSlot ? survivors : settling).add(l);
    }
    if (settling.isEmpty()) {
      return this; // nothing is settled yet — unchanged
    }
    // HC21: the settled store may watch this fold (UTxO pins log their priors before the writes).
    // Without a watcher the floor is MAX_VALUE and no source-slot map is built.
    long watchFloor = settled.beginFold(settledSlot);
    try {
      Map<UtxoKey, UtxoLookup> folded = new HashMap<>(); // newest-wins (first seen walking down)
      Map<UtxoKey, Long> announced = watchFloor == Long.MAX_VALUE ? null : new HashMap<>();
      for (OverlayLayer l : settling) {
        boolean watched = announced != null && l.slot() > watchFloor;
        for (Map.Entry<UtxoKey, UtxoLookup> e : l.diffs().entrySet()) {
          if (folded.putIfAbsent(e.getKey(), e.getValue()) == null && watched) {
            announced.put(e.getKey(), l.slot()); // this layer's verdict is the one written
          }
        }
      }
      if (announced != null && !announced.isEmpty()) {
        settled.beforeFoldWrites(settledSlot, announced); // before the first write
      }
      // Apply the merged settled diffs to the backing, then settle them into a run.
      folded.forEach(
          (k, v) -> {
            if (v instanceof UtxoLookup.Present p) {
              settled.put(k.txId(), k.ix(), p.value(), settledSlot);
            } else { // Tombstone
              settled.delete(k.txId(), k.ix(), settledSlot);
            }
          });
      try {
        settled.flush(settledSlot);
      } catch (IOException e) {
        // CN158: a disk fault is a storage failure (upstream FsError -> ShutdownNode), not a raw IO one.
        throw new StorageException("folding settled UTxO layers failed", e);
      }
    } finally {
      settled.endFold(settledSlot);
    }
    // Rebuild the surviving (volatile) layers oldest→newest, re-anchored (the bottom's parent
    // null), sharing rebuilt instances through the caller's memo (STO5-2).
    return new LedgerHandle(rebuildShared(survivors, shared), settled);
  }

  /**
   * A handle truncated to {@code slot} (a rollback, ADR-0023 L2.3 B2): its head is the deepest
   * volatile layer with {@code layer.slot() <= slot}, so every layer newer than {@code slot} is
   * dropped. If {@code slot} is at or above the current head this returns {@code this} (nothing to
   * drop); if it is below every volatile layer the result is the base handle (reads go straight to
   * the settled backing). O(dropped layers); the dropped layers become unreferenced (GC-reclaimed).
   * Rolling back is thus a chain walk, never a value-undo.
   */
  public LedgerHandle truncateTo(long slot) {
    OverlayLayer h = head;
    while (h != null && h.slot() > slot) {
      h = h.parent();
    }
    return h == head ? this : new LedgerHandle(h, settled);
  }

  /**
   * The net effect of all volatile layers as one map (newest-wins): every key changed in the
   * volatile window mapped to its current {@link UtxoLookup.Present} (a live create) or {@link
   * UtxoLookup.Tombstone} (a spend). A settled-backing enumeration overlays the volatile window
   * with this — add the {@code Present} entries, hide the keys whose net is a {@code Tombstone}.
   * Agrees with {@link #lookup}: {@code volatileNet().get(k)} equals walking the chain for {@code
   * k}. O(total layer entries).
   */
  public Map<UtxoKey, UtxoLookup> volatileNet() {
    Map<UtxoKey, UtxoLookup> net = new HashMap<>();
    for (OverlayLayer l = head; l != null; l = l.parent()) {
      for (Map.Entry<UtxoKey, UtxoLookup> e : l.diffs().entrySet()) {
        net.putIfAbsent(e.getKey(), e.getValue()); // newest (first seen walking down) wins
      }
    }
    return net;
  }

  /**
   * Re-anchor a fork past {@code settledSlot} WITHOUT re-settling (ADR-0023 L2.3 C3): drop every
   * layer at or below {@code settledSlot}, keeping the layers above as a fresh chain. Unlike {@link
   * #foldThrough} this does NOT write to the backing — the caller has already settled that common
   * prefix (e.g. via one representative fork of a multi-fork window), so the other forks just shed
   * the now-redundant prefix. The dropped layers are GC-reclaimed. O(surviving layers).
   */
  public LedgerHandle dropSettledPrefix(long settledSlot) {
    return dropSettledPrefix(settledSlot, new IdentityHashMap<>());
  }

  /**
   * STO5-2: the {@link MultiForkUtxo#foldThrough} overload — re-anchor past {@code settledSlot}
   * through the shared memo, so a surviving layer shared with the selected fork reuses the selected
   * fork's rebuilt instance (see {@link #foldThrough(long, IdentityHashMap)}).
   */
  LedgerHandle dropSettledPrefix(
      long settledSlot, IdentityHashMap<OverlayLayer, OverlayLayer> shared) {
    List<OverlayLayer> survivors = new ArrayList<>(); // newest→oldest
    boolean anyDropped = false;
    for (OverlayLayer l = head; l != null; l = l.parent()) {
      if (l.slot() > settledSlot) {
        survivors.add(l);
      } else {
        anyDropped = true;
      }
    }
    if (!anyDropped) {
      return this;
    }
    return new LedgerHandle(rebuildShared(survivors, shared), settled);
  }

  /**
   * STO5-2: rebuild {@code survivors} (newest→oldest) oldest→newest with a {@code null} bottom
   * parent, mapping each surviving old {@link OverlayLayer} to a single rebuilt instance in {@code
   * shared}. The first fork processed populates the memo; every sibling fork reuses it for the
   * layers it shares, so the common prefix keeps {@code ==} identity.
   */
  private static OverlayLayer rebuildShared(
      List<OverlayLayer> survivors, IdentityHashMap<OverlayLayer, OverlayLayer> shared) {
    OverlayLayer rebuilt = null;
    for (int i = survivors.size() - 1; i >= 0; i--) {
      OverlayLayer old = survivors.get(i);
      OverlayLayer memo = shared.get(old);
      if (memo != null) {
        rebuilt = memo;
      } else {
        rebuilt = new OverlayLayer(rebuilt, old.slot(), old.diffs());
        shared.put(old, rebuilt);
      }
    }
    return rebuilt;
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
  SettledStore settled() {
    return settled;
  }
}
