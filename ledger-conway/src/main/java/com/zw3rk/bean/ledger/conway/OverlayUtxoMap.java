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
package com.zw3rk.bean.ledger.conway;

import java.util.AbstractMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * A mutable UTxO map that layers a small heap overlay over an <b>immutable base</b> map, which it
 * never mutates. Reads fall through overlay → base; writes (put/remove) touch only the overlay (a
 * tombstone set hides a removed base entry). This is a drop-in for {@code new HashMap<>(base)} that
 * does <b>not copy the base</b> — so the base can be an off-heap, decode-on-demand view of the
 * snapshot UTxO ({@code RawUtxoEntryView}) and the resident set stays bounded by the mutations made
 * while validating, not by the UTxO size.
 *
 * <p>It supports exactly the operations {@link LedgerValidator} performs on its working UTxO —
 * {@code get}, {@code containsKey}, {@code put}, {@code remove}, {@code size} — with the standard
 * {@link Map} return-value contracts ({@code remove} returns the prior value, which the validator's
 * undo recorder relies on). Iteration ({@link #entrySet}) is deliberately unsupported:
 * materialising an off-heap base would defeat the purpose, and it guards against an accidental
 * {@code new HashMap<>(thisMap)} re-copy.
 */
public final class OverlayUtxoMap extends AbstractMap<Transaction.Input, UtxoEntry> {

  /** Marks a key probed in the base and found absent (distinct from "never probed"). */
  private static final Object ABSENT = new Object();

  private final Map<Transaction.Input, UtxoEntry> base; // immutable; never written
  private final Map<Transaction.Input, UtxoEntry> overlay = new HashMap<>();
  private final Set<Transaction.Input> tombstones = new HashSet<>(); // base keys hidden by a remove
  private int delta; // size() == base.size() + delta (entries added minus removed, net of base)

  // Block-validation mode (see forBlockValidation): the base is probed at most once per key.
  private final boolean cacheBase;
  // key -> UtxoEntry | ABSENT; null unless cacheBase
  private final Map<Transaction.Input, Object> baseCache;

  public OverlayUtxoMap(Map<Transaction.Input, UtxoEntry> base) {
    this(base, false);
  }

  private OverlayUtxoMap(Map<Transaction.Input, UtxoEntry> base, boolean cacheBase) {
    this.base = base;
    this.cacheBase = cacheBase;
    this.baseCache = cacheBase ? new HashMap<>() : null;
  }

  /**
   * A map for validating one block (or leg) over a base that does not change for the map's
   * lifetime. Every base key is probed at most once: the result — entry or {@link #ABSENT} — is
   * cached, so the {@code containsKey}→{@code get}→{@code remove} sequence the validator runs per
   * spent input costs one base walk and one decode instead of three. Newly created outputs go
   * through {@link #putFresh}, which never probes the base.
   *
   * <p>Differences from {@code new OverlayUtxoMap(base)} (which Mempool keeps, since it needs live
   * base visibility and an exact {@code size()}): the base is assumed frozen, and {@link #size}
   * / {@link #isEmpty} are unsupported because {@code putFresh} does not track the size delta.
   */
  public static OverlayUtxoMap forBlockValidation(Map<Transaction.Input, UtxoEntry> base) {
    return new OverlayUtxoMap(base, true);
  }

  @Override
  public UtxoEntry get(Object key) {
    if (tombstones.contains(key)) {
      return null;
    }
    UtxoEntry inOverlay = overlay.get(key);
    if (inOverlay != null) {
      return inOverlay; // values are never null
    }
    if (cacheBase) {
      Object cached = baseCache.get(key);
      if (cached != null) {
        return cached == ABSENT ? null : (UtxoEntry) cached;
      }
    }
    AdmissionCostProbe.baseLookup(); // WS74-B: default-off measurement hook
    UtxoEntry v = base.get(key);
    if (cacheBase && key instanceof Transaction.Input inp) {
      baseCache.put(inp, v != null ? v : ABSENT);
    }
    return v;
  }

  @Override
  public boolean containsKey(Object key) {
    // Index-only base probe: unlike get(), this never materialises the base value (which may be
    // a decode-on-demand off-heap view). Equivalent to `get(key) != null` — values are never
    // null, so presence and non-null lookup coincide.
    if (tombstones.contains(key)) {
      return false;
    }
    if (overlay.containsKey(key)) {
      return true;
    }
    if (cacheBase) {
      Object cached = baseCache.get(key);
      if (cached != null) {
        return cached != ABSENT;
      }
      // Block validation reads the entry right after: resolve it once and cache it.
      return get(key) != null;
    }
    AdmissionCostProbe.baseLookup(); // WS74-B: default-off measurement hook
    return base.containsKey(key);
  }

  @Override
  public UtxoEntry put(Transaction.Input key, UtxoEntry value) {
    UtxoEntry prior = get(key);
    tombstones.remove(key);
    overlay.put(key, value);
    if (prior == null) {
      delta++; // a new key (absent from both overlay and base)
    }
    return prior;
  }

  /**
   * Insert a <b>newly created</b> output (a fresh {@code (txId, index)}) in block-validation mode
   * without probing the base: a produced output cannot already exist, so the prior-value lookup
   * {@link #put} makes is pure waste (a miss-scan of the base). Returns nothing, so it does not
   * stand in for {@link Map#put}; the size delta is not tracked ({@link #size} is unsupported in
   * this mode). Outside block-validation mode it is exactly {@link #put}.
   */
  public void putFresh(Transaction.Input key, UtxoEntry value) {
    if (!cacheBase) {
      put(key, value);
      return;
    }
    tombstones.remove(key);
    overlay.put(key, value);
  }

  /** True for a map made by {@link #forBlockValidation}. */
  public boolean isBlockValidationMode() {
    return cacheBase;
  }

  @Override
  public UtxoEntry remove(Object key) {
    UtxoEntry prior = get(key);
    if (prior == null) {
      return null; // already absent — nothing to remove, size unchanged
    }
    overlay.remove(key);
    boolean inBase;
    Object cached = cacheBase ? baseCache.get(key) : null;
    if (cached != null) {
      inBase = cached != ABSENT; // already probed: no second base walk
    } else {
      AdmissionCostProbe.baseLookup(); // WS74-B: default-off measurement hook
      inBase = base.containsKey(key);
      if (cacheBase && !inBase) {
        baseCache.put((Transaction.Input) key, ABSENT); // a putFresh output: never in the base
      }
    }
    if (inBase) {
      tombstones.add(
          (Transaction.Input) key); // hide the base entry (key is an Input — prior != null)
    }
    delta--;
    return prior;
  }

  /**
   * I6 (the at-cap incremental shed): revert {@code key} to <b>base visibility</b> — forget any
   * overlay write <em>and</em> any tombstone for it, so reads fall through to the base again. This
   * is the undo primitive {@code Mempool.admitAtCapShedOldest} needs and {@link #remove} cannot
   * express: removing an evicted transaction's produced output must make the key <em>absent</em>
   * (not tombstoned over a base entry that may have appeared meanwhile), and releasing its spend of
   * a base entry must lift the tombstone without copying the base value into the overlay. The
   * {@code delta} bookkeeping stays exact against the current base, mirroring put/remove.
   */
  void erase(Transaction.Input key) {
    boolean wasVisible = containsKey(key);
    overlay.remove(key);
    tombstones.remove(key);
    AdmissionCostProbe.baseLookup(); // WS74-B: default-off measurement hook
    boolean nowVisible = base.containsKey(key);
    if (wasVisible != nowVisible) {
      delta += nowVisible ? 1 : -1;
    }
  }

  @Override
  public int size() {
    requireSizeTracked();
    return base.size() + delta;
  }

  private void requireSizeTracked() {
    if (cacheBase) {
      throw new UnsupportedOperationException(
          "size is not tracked in block-validation mode (putFresh skips the delta)");
    }
  }

  @Override
  public boolean isEmpty() {
    return size() == 0;
  }

  @Override
  public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
    throw new UnsupportedOperationException(
        "OverlayUtxoMap is not iterable — the base may be off-heap; use"
            + " get/containsKey/put/remove");
  }
}
