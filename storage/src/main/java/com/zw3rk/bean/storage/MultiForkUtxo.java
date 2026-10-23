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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The L2.3 C1–C3 multi-fork ledger: a {@link LedgerHandle} per candidate chain over <b>one shared
 * settled backing</b> (ADR-0023). Each candidate is an immutable diff-layer chain, so a {@link
 * #fork} is O(1) copy-on-write (the child shares the parent's chain until it diverges), and a
 * {@link #adopt} (chain selection switching forks) is an O(1) pointer swap — no rollback-replay of
 * the UTxO. This is the cardano-node V2 {@code LedgerSeq}/{@code Forker} model: many cheap
 * concurrent ledger versions over shared immutable runs, the substrate the multi-peer fork choice
 * and Leios's speculative IB/EB application (L2.4) build on.
 *
 * <p><b>Memory.</b> All live candidates diverge within the rollback window k; below the min-common
 * settled point (≥k deep, agreed by every fork, never rolled back) the prefix is shared and folded
 * into the backing by {@link #foldThrough}, which settles it <i>once</i> and re-anchors the rest
 * with {@link LedgerHandle#dropSettledPrefix}. So the resident layers are bounded by {@code (live
 * forks × their divergence)}, not by chain length.
 *
 * <p><b>Threading.</b> Single-writer: the follow/selection loop owns the fork set (it mutates under
 * its own monitor) and publishes {@link #selected} (an immutable handle) to the live-UTxO view for
 * concurrent readers. This class is not internally synchronized.
 */
public final class MultiForkUtxo {

  private final SettledStore settled;
  private final Map<Object, LedgerHandle> forks = new HashMap<>();
  private Object selectedId;

  /** A multi-fork ledger rooted at one candidate ({@code rootId}) anchored on {@code settled}. */
  public MultiForkUtxo(SettledStore settled, Object rootId) {
    this.settled = settled;
    forks.put(rootId, LedgerHandle.base(settled));
    this.selectedId = rootId;
  }

  /** The selected candidate's handle — the live UTxO view to publish to readers. */
  public LedgerHandle selected() {
    return forks.get(selectedId);
  }

  /** The id of the selected candidate. */
  public Object selectedId() {
    return selectedId;
  }

  /** A candidate's current handle, or {@code null} if no such fork. */
  public LedgerHandle handle(Object forkId) {
    return forks.get(forkId);
  }

  /**
   * Start a new candidate {@code childId} sharing {@code parentId}'s chain — O(1) copy-on-write
   * (the immutable handle is shared until the child diverges via {@link #apply}).
   */
  public void fork(Object parentId, Object childId) {
    LedgerHandle parent = forks.get(parentId);
    if (parent == null) {
      throw new IllegalArgumentException("unknown parent fork " + parentId);
    }
    forks.put(childId, parent);
  }

  /** Extend candidate {@code forkId} with a block's {@code diff} at {@code slot} (a new layer). */
  public void apply(Object forkId, Map<UtxoKey, UtxoLookup> diff, long slot) {
    LedgerHandle h = forks.get(forkId);
    if (h == null) {
      throw new IllegalArgumentException("unknown fork " + forkId);
    }
    forks.put(forkId, h.apply(diff, slot));
  }

  /**
   * Publish an externally-computed successor {@code handle} for {@code forkId} (it must already be
   * a registered fork). This is the seam for application paths that build a fork's next handle
   * <i>off-line</i> over the immutable {@link LedgerHandle} chain — e.g. the Leios EB applicator,
   * which validates and extends a fork's handle through {@link LedgerHandle#apply} and then writes
   * the result back here. The handle the caller passes must be a successor of (or equal to) the
   * fork's current handle, so the per-fork chain stays linear; passing an unrelated handle would
   * silently rewrite the fork's history.
   */
  public void replace(Object forkId, LedgerHandle handle) {
    if (!forks.containsKey(forkId)) {
      throw new IllegalArgumentException("unknown fork " + forkId);
    }
    forks.put(forkId, handle);
  }

  /** Adopt {@code forkId} as the selected chain — an O(1) switch (the reorg payoff). */
  public void adopt(Object forkId) {
    if (!forks.containsKey(forkId)) {
      throw new IllegalArgumentException("unknown fork " + forkId);
    }
    this.selectedId = forkId;
  }

  /** Drop a losing candidate; its exclusive layers become unreferenced (GC-reclaimed). */
  public void prune(Object forkId) {
    if (forkId.equals(selectedId)) {
      throw new IllegalStateException("cannot prune the selected fork " + forkId);
    }
    forks.remove(forkId);
  }

  public int forkCount() {
    return forks.size();
  }

  public Set<Object> forkIds() {
    return Set.copyOf(forks.keySet());
  }

  /**
   * Settle the common prefix at or below {@code settledSlot} into the shared backing (once, via the
   * selected fork) and re-anchor every fork past it. The caller guarantees {@code settledSlot} is
   * the min-common settled point — ≥k deep below every live fork's tip — so all forks share that
   * prefix; settling it once and shedding it from the rest keeps the volatile chains bounded
   * without double-applying the diffs to the backing.
   *
   * <p><b>Precondition (unchecked here).</b> {@code settledSlot} must not exceed {@link
   * #minCommonSettledSlot()} — i.e. it must lie within the prefix every live fork shares with the
   * selected fork. Folding a slot a fork has diverged at would settle the selected fork's diffs and
   * then drop that fork's <i>different</i> sub-slot layers, silently corrupting its reads. Callers
   * that take a slot from outside this class should use {@link #settleTo} (D4), which clamps to the
   * safe anchor; {@code foldThrough} keeps the raw, precondition-trusting contract for the internal
   * follow path that already guarantees the slot is common.
   */
  public void foldThrough(long settledSlot) {
    // STO5-2: one memo shared by the selected fork and every sibling, so the surviving layers
    // above settledSlot that were one object before the settle are one object after it.
    IdentityHashMap<OverlayLayer, OverlayLayer> shared = new IdentityHashMap<>();
    forks.put(
        selectedId,
        forks.get(selectedId).foldThrough(settledSlot, shared)); // settle once + re-anchor
    for (Map.Entry<Object, LedgerHandle> e : forks.entrySet()) {
      if (!e.getKey().equals(selectedId)) {
        e.setValue(e.getValue().dropSettledPrefix(settledSlot, shared)); // re-anchor, no re-settle
      }
    }
  }

  /**
   * <b>D4 — the safe settle anchor.</b> The deepest slot every live fork still shares with the
   * selected fork, so the highest slot it is safe to {@link #foldThrough}. Because a {@link #fork}
   * shares its parent's immutable {@link OverlayLayer} chain by reference and {@link #apply} only
   * <i>prepends</i> a new head, two forks always share a <b>suffix</b> of layers (the oldest,
   * common ones) by object identity; above their divergence point each carries its own layers. The
   * anchor is the highest slot of a layer that lies in that common-shared suffix of <i>every</i>
   * fork.
   *
   * <p>Settling at or below this slot only ever folds layers all forks agree on, so re-anchoring
   * the divergent forks ({@link LedgerHandle#dropSettledPrefix}) drops exactly the prefix they too
   * no longer need — never a divergent layer. If the forks do not even share their oldest layer (a
   * fork is anchored above another's bottom, e.g. it was already re-anchored), nothing new is safe
   * and this returns the current settled tip ({@link SettledStore#highestFlushedSlot()}), i.e.
   * "settle nothing." With a single live fork the whole chain is trivially common, so the anchor is
   * that fork's tip.
   */
  public long minCommonSettledSlot() {
    LedgerHandle sel = forks.get(selectedId);
    // The selected fork's layers, newest→oldest (the spine the others share a suffix of).
    List<OverlayLayer> spine = new ArrayList<>();
    for (OverlayLayer l = sel.head(); l != null; l = l.parent()) {
      spine.add(l);
    }
    long settledTip = settled.highestFlushedSlot();
    if (spine.isEmpty()) {
      return settledTip; // the selected fork is the bare base — nothing volatile to settle
    }
    // Intersect every other fork's layer identities; the common-shared suffix is the spine's tail
    // contained in all of them. Walk the spine oldest→newest and stop at the first non-shared
    // layer.
    List<Set<OverlayLayer>> others = new ArrayList<>();
    for (Map.Entry<Object, LedgerHandle> e : forks.entrySet()) {
      if (e.getKey().equals(selectedId)) {
        continue;
      }
      Set<OverlayLayer> ids = new HashSet<>();
      for (OverlayLayer l = e.getValue().head(); l != null; l = l.parent()) {
        ids.add(l);
      }
      others.add(ids);
    }
    long anchor = settledTip; // nothing shared yet
    for (int i = spine.size() - 1; i >= 0; i--) { // oldest → newest
      OverlayLayer layer = spine.get(i);
      boolean sharedByAll = true;
      for (Set<OverlayLayer> ids : others) {
        if (!ids.contains(layer)) {
          sharedByAll = false;
          break;
        }
      }
      if (!sharedByAll) {
        break; // divergence reached — no layer at or above this slot is safe
      }
      anchor = layer.slot();
    }
    return anchor;
  }

  /**
   * <b>D4 — settle as far as is safe, clamped to {@link #minCommonSettledSlot()}.</b> Settles the
   * common prefix at or below {@code min(requestedSlot, minCommonSettledSlot())} into the backing
   * (via {@link #foldThrough}) and returns the slot actually settled. A request past a live fork's
   * divergence is clamped down rather than corrupting that fork — the public, precondition-free
   * entry point for bounding speculative-handle memory. If the clamped slot is at or below the
   * current settled tip there is nothing new to fold and the backing is left untouched.
   */
  public long settleTo(long requestedSlot) {
    long safe = Math.min(requestedSlot, minCommonSettledSlot());
    if (safe > settled.highestFlushedSlot()) {
      foldThrough(safe);
    }
    return safe;
  }
}
