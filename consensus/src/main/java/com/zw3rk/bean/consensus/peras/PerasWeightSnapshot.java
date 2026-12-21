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
package com.zw3rk.bean.consensus.peras;

import java.util.Arrays;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Immutable, fingerprinted map from a boosted block point {@code (slot, headerHash32)} to its
 * accumulated Peras boost weight — Bean's port of upstream {@code PerasWeightSnapshot} ({@code
 * Peras/Weight.hs}: {@code Map (Point blk) PerasWeight}).
 *
 * <p>Semantics ported faithfully:
 *
 * <ul>
 *   <li>Duplicate points <b>sum</b> ({@code addToPerasWeightSnapshot} is {@code Map.insertWith
 *       (<>)} over the {@code Sum Word64} monoid — multiple certs boosting the same block
 *       accumulate; distinct blocks along a chain each carry their own entry and sum over a
 *       fragment).
 *   <li>{@link #pruneAtOrBefore(long)} drops points with slot <em>strictly below</em> the given
 *       slot (upstream {@code prunePerasWeightSnapshot} drops {@code pointSlot < slot}; a point
 *       AT the immutable tip slot is kept — the spec's "prune strictly at the settled tip" means
 *       never prune a point that is still adoptable, i.e. callers pass the settled tip slot and
 *       points at that slot survive).
 *   <li>The {@code Origin} (genesis) boosted block is a distinct key, mirroring upstream {@code
 *       GenesisPoint}.
 * </ul>
 *
 * <p>Immutability: {@link #add} / {@link #pruneAtOrBefore} return new snapshots; the backing map
 * is an unmodifiable sorted copy. Safe for lock-free publication to {@code MultiPeerFollower} /
 * {@code MultiPeerSelection} / {@code ForgeSyncGate} readers.
 *
 * <p>{@link #fingerprint()} is a content hash (FNV-1a 64 over the canonical sorted entries, mixed
 * with the entry count) — cheap change detection for the out-of-band cert wakeup: the fingerprint
 * changes iff the content changes, and {@link #EMPTY} has a fixed fingerprint that no non-empty
 * snapshot produced by {@link #add} can collide with in practice (the count mix-in separates
 * them). Weights are stored as raw unsigned {@code long}s (upstream {@code Word64}); addition
 * wraps modulo 2<sup>64</sup>, matching {@code PerasWeight.plus}.
 */
public final class PerasWeightSnapshot {

  /** A snapshot key: a non-origin point {@code (slot, hash32)}. Origin is tracked separately. */
  private record Key(long slot, byte[] hash) implements Comparable<Key> {
    Key {
      hash = Objects.requireNonNull(hash, "hash").clone();
      if (hash.length != 32) {
        throw new IllegalArgumentException("Peras point hash must be 32 bytes, got " + hash.length);
      }
    }

    @Override
    public int compareTo(Key other) {
      int bySlot = Long.compareUnsigned(slot, other.slot);
      return bySlot != 0 ? bySlot : Arrays.compareUnsigned(hash, other.hash);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Key that && slot == that.slot && Arrays.equals(hash, that.hash);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(slot) + Arrays.hashCode(hash);
    }
  }

  /** The empty snapshot — Peras-off behaviour (legacy Praos order is preserved exactly). */
  public static final PerasWeightSnapshot EMPTY = new PerasWeightSnapshot(new TreeMap<>(), 0L);

  private final NavigableMap<Key, Long> boosts;
  private final long originBoost;
  private final long fingerprint;

  private PerasWeightSnapshot(NavigableMap<Key, Long> boosts, long originBoost) {
    this.boosts = boosts;
    this.originBoost = originBoost;
    this.fingerprint = computeFingerprint(boosts, originBoost);
  }

  private static long computeFingerprint(NavigableMap<Key, Long> boosts, long originBoost) {
    // FNV-1a 64-bit over a canonical encoding: entry count, origin boost, then each
    // (slot, hash, weight) in sorted order. Deterministic across JVMs (no hashCode()).
    long h = 0xcbf29ce484222325L;
    h = mix(h, boosts.size());
    h = mix(h, originBoost);
    for (Map.Entry<Key, Long> e : boosts.entrySet()) {
      h = mix(h, e.getKey().slot());
      for (byte b : e.getKey().hash()) {
        h ^= (b & 0xffL);
        h *= 0x100000001b3L;
      }
      h = mix(h, e.getValue());
    }
    return h;
  }

  private static long mix(long h, long v) {
    // Fold all 8 bytes (FNV-1a per byte) so adjacent weights/slots cannot alias trivially.
    for (int i = 0; i < 8; i++) {
      h ^= (v >>> (8 * i)) & 0xffL;
      h *= 0x100000001b3L;
    }
    return h;
  }

  /** Build a snapshot from boosted points (duplicate points sum, upstream {@code mkPerasWeightSnapshot}). */
  public static PerasWeightSnapshot of(Map<PerasBoostedBlock.Point, Long> points) {
    Objects.requireNonNull(points, "points");
    PerasWeightSnapshot snapshot = EMPTY;
    for (Map.Entry<PerasBoostedBlock.Point, Long> e : points.entrySet()) {
      snapshot = snapshot.add(e.getKey().slot(), e.getKey().hash(), e.getValue());
    }
    return snapshot;
  }

  /** Build a snapshot from {@link PerasBoostedBlock}s (Origin entries sum into the origin boost). */
  public static PerasWeightSnapshot ofBoosted(Map<PerasBoostedBlock, Long> boosted) {
    Objects.requireNonNull(boosted, "boosted");
    PerasWeightSnapshot snapshot = EMPTY;
    for (Map.Entry<PerasBoostedBlock, Long> e : boosted.entrySet()) {
      snapshot = snapshot.addBoosted(e.getKey(), e.getValue());
    }
    return snapshot;
  }

  /** A new snapshot with {@code weight} added on top of any existing boost at {@code (slot, hash)}. */
  public PerasWeightSnapshot add(long slot, byte[] hash, long weight) {
    TreeMap<Key, Long> copy = new TreeMap<>(boosts);
    copy.merge(new Key(slot, hash), weight, Long::sum);
    return new PerasWeightSnapshot(copy, originBoost);
  }

  /** A new snapshot with {@code weight} added for a {@link PerasBoostedBlock} (Origin sums separately). */
  public PerasWeightSnapshot addBoosted(PerasBoostedBlock boosted, long weight) {
    Objects.requireNonNull(boosted, "boosted");
    if (boosted.isOrigin()) {
      return new PerasWeightSnapshot(new TreeMap<>(boosts), originBoost + weight);
    }
    PerasBoostedBlock.Point point = boosted.point().orElseThrow();
    return add(point.slot(), point.hash(), weight);
  }

  /** A new snapshot with {@code weight} added for a {@link PerasBoostedBlock.Point}. */
  public PerasWeightSnapshot add(PerasBoostedBlock.Point point, long weight) {
    Objects.requireNonNull(point, "point");
    return add(point.slot(), point.hash(), weight);
  }

  /**
   * The boost weight at {@code (slot, hash32)}, or {@code 0} when absent (upstream {@code
   * weightBoostOfPoint} with {@code mempty}). The returned long is the raw unsigned sum.
   */
  public long weightOf(long slot, byte[] hash) {
    Long weight = boosts.get(new Key(slot, hash));
    return weight == null ? 0L : weight;
  }

  /** The boost weight for a {@link PerasBoostedBlock} (Origin reads the genesis entry). */
  public long weightOf(PerasBoostedBlock boosted) {
    Objects.requireNonNull(boosted, "boosted");
    if (boosted.isOrigin()) {
      return originBoost;
    }
    PerasBoostedBlock.Point point = boosted.point().orElseThrow();
    return weightOf(point.slot(), point.hash());
  }

  /** The boost weight at a point, or {@code 0} when absent. */
  public long weightOf(PerasBoostedBlock.Point point) {
    Objects.requireNonNull(point, "point");
    return weightOf(point.slot(), point.hash());
  }

  /**
   * Sum of boosts over a fragment's points (upstream {@code weightBoostOfFragment}, excluding the
   * anchor — callers pass exactly the blocks to sum). Wrapping unsigned addition (Sum Word64).
   */
  public long totalBoostOnFragment(Iterable<PerasBoostedBlock.Point> points) {
    if (isEmpty()) {
      return 0L;
    }
    long total = 0L;
    for (PerasBoostedBlock.Point point : points) {
      total += weightOf(point);
    }
    return total;
  }

  public boolean isEmpty() {
    return boosts.isEmpty() && originBoost == 0L;
  }

  public int size() {
    return boosts.size() + (originBoost != 0L ? 1 : 0);
  }

  /**
   * A new snapshot dropping every point with slot strictly below {@code immutableTipSlot}
   * (upstream {@code prunePerasWeightSnapshot}: {@code pointSlot < slot} is too old; the Origin
   * entry, which has no slot, is dropped whenever the snapshot is pruned past genesis — it can
   * never be adoptable once any block is settled, and keeping it would pin weight forever).
   * Callers MUST pass {@code ImmutableDb}'s settled tip slot — never an earlier slot.
   */
  public PerasWeightSnapshot pruneAtOrBefore(long immutableTipSlot) {
    TreeMap<Key, Long> kept = new TreeMap<>();
    for (Map.Entry<Key, Long> e : boosts.entrySet()) {
      if (Long.compareUnsigned(e.getKey().slot(), immutableTipSlot) >= 0) {
        kept.put(e.getKey(), e.getValue());
      }
    }
    // Upstream parity: the Origin point's slot is below any NotOrigin slot, so every prune call
    // (which only happens once an immutable tip exists) drops it.
    long keptOrigin = 0L;
    if (kept.equals(boosts) && keptOrigin == originBoost) {
      return this;
    }
    return new PerasWeightSnapshot(kept, keptOrigin);
  }

  /** Content hash of this snapshot (see class doc) — cheap change detection for wakeups. */
  public long fingerprint() {
    return fingerprint;
  }

  /** The boosted points with weights, sorted by point (upstream {@code perasWeightSnapshotToList}). */
  public Map<PerasBoostedBlock.Point, Long> toMap() {
    TreeMap<PerasBoostedBlock.Point, Long> out = new TreeMap<>(
        (a, b) -> {
          int bySlot = Long.compareUnsigned(a.slot(), b.slot());
          return bySlot != 0 ? bySlot : Arrays.compareUnsigned(a.hash(), b.hash());
        });
    if (originBoost != 0L) {
      // Origin is exposed via weightOf(origin); toMap carries only real points (documented).
    }
    for (Map.Entry<Key, Long> e : boosts.entrySet()) {
      out.put(new PerasBoostedBlock.Point(e.getKey().slot(), e.getKey().hash()), e.getValue());
    }
    return java.util.Collections.unmodifiableMap(out);
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof PerasWeightSnapshot that
        && originBoost == that.originBoost
        && boosts.equals(that.boosts);
  }

  @Override
  public int hashCode() {
    return Objects.hash(boosts, originBoost);
  }

  @Override
  public String toString() {
    return "PerasWeightSnapshot{size=" + size() + ", fingerprint=" + fingerprint + "}";
  }
}
