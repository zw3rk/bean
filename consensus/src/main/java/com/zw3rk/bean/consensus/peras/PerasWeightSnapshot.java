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

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
 *   <li>{@link #pruneStrictlyBefore(long)} drops points with slot <em>strictly below</em> the given
 *       slot (upstream {@code prunePerasWeightSnapshot} drops {@code pointSlot < slot}; a point AT
 *       the immutable tip slot is kept — the spec's "prune strictly at the settled tip" means never
 *       prune a point that is still adoptable, i.e. callers pass the settled tip slot and points at
 *       that slot survive).
 *   <li>The {@code Origin} (genesis) boosted block is a distinct key, mirroring upstream {@code
 *       GenesisPoint}.
 * </ul>
 *
 * <p>Immutability: {@link #add} / {@link #pruneStrictlyBefore} return new snapshots; the backing
 * map is an unmodifiable sorted copy. Safe for lock-free publication to {@code MultiPeerFollower} /
 * {@code MultiPeerSelection} / {@code ForgeSyncGate} readers.
 *
 * <p>{@link #fingerprint()} is a content hash (SHA-256 over the canonical sorted entries, truncated
 * to 64 bits) — cheap change detection for the out-of-band cert wakeup. Weights are stored as
 * non-negative {@code long}s; addition saturates at {@link Long#MAX_VALUE} (never wraps negative or
 * modulo 2<sup>64</sup>), and {@code add(..., 0)} is a no-op. ABA (add then prune back to identical
 * content) is distinguished by the follower's monotonic wake generation, not by this content
 * fingerprint.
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
    // SHA-256 over a canonical encoding (entry count, origin boost, then each
    // (slot, hash, weight) in sorted order), truncated to the first 8 bytes. Content-addressed:
    // insertion order never affects it. Deterministic across JVMs.
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update(longBytes(boosts.size()));
      digest.update(longBytes(originBoost));
      for (Map.Entry<Key, Long> e : boosts.entrySet()) {
        digest.update(longBytes(e.getKey().slot()));
        digest.update(e.getKey().hash());
        digest.update(longBytes(e.getValue()));
      }
      byte[] out = digest.digest();
      long h = 0L;
      for (int i = 0; i < 8; i++) {
        h = (h << 8) | (out[i] & 0xffL);
      }
      return h;
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static byte[] longBytes(long v) {
    byte[] b = new byte[8];
    for (int i = 7; i >= 0; i--) {
      b[i] = (byte) v;
      v >>>= 8;
    }
    return b;
  }

  /**
   * Saturating addition at {@link Long#MAX_VALUE} (negative results clamp to {@link
   * Long#MIN_VALUE}).
   */
  public static long saturatingAdd(long a, long b) {
    long r = a + b;
    if (((a ^ r) & (b ^ r)) < 0) {
      return a < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
    }
    return r;
  }

  private static void requireNonNegativeWeight(long weight) {
    if (weight < 0) {
      throw new IllegalArgumentException("Peras weight must be non-negative, got " + weight);
    }
  }

  /**
   * Build a snapshot from boosted points (duplicate points sum, upstream {@code
   * mkPerasWeightSnapshot}).
   */
  public static PerasWeightSnapshot of(Map<PerasBoostedBlock.Point, Long> points) {
    Objects.requireNonNull(points, "points");
    PerasWeightSnapshot snapshot = EMPTY;
    for (Map.Entry<PerasBoostedBlock.Point, Long> e : points.entrySet()) {
      snapshot = snapshot.add(e.getKey().slot(), e.getKey().hash(), e.getValue());
    }
    return snapshot;
  }

  /**
   * Build a snapshot from {@link PerasBoostedBlock}s (Origin entries sum into the origin boost).
   */
  public static PerasWeightSnapshot ofBoosted(Map<PerasBoostedBlock, Long> boosted) {
    Objects.requireNonNull(boosted, "boosted");
    PerasWeightSnapshot snapshot = EMPTY;
    for (Map.Entry<PerasBoostedBlock, Long> e : boosted.entrySet()) {
      snapshot = snapshot.addBoosted(e.getKey(), e.getValue());
    }
    return snapshot;
  }

  /**
   * A new snapshot with {@code weight} added on top of any existing boost at {@code (slot, hash)}.
   */
  public PerasWeightSnapshot add(long slot, byte[] hash, long weight) {
    // Validate the hash length first (via Key), then a zero weight is a pure no-op.
    Key key = new Key(slot, hash);
    requireNonNegativeWeight(weight);
    if (weight == 0L) {
      return this;
    }
    TreeMap<Key, Long> copy = new TreeMap<>(boosts);
    copy.merge(key, weight, PerasWeightSnapshot::saturatingAdd);
    return new PerasWeightSnapshot(copy, originBoost);
  }

  /**
   * A new snapshot with {@code weight} added for a {@link PerasBoostedBlock} (Origin sums
   * separately).
   */
  public PerasWeightSnapshot addBoosted(PerasBoostedBlock boosted, long weight) {
    Objects.requireNonNull(boosted, "boosted");
    requireNonNegativeWeight(weight);
    if (weight == 0L) {
      return this;
    }
    if (boosted.isOrigin()) {
      return new PerasWeightSnapshot(new TreeMap<>(boosts), saturatingAdd(originBoost, weight));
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
   * weightBoostOfPoint} with {@code mempty}). The returned long is the saturating sum accumulated
   * by {@link #add(long, byte[], long)} (never wraps).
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
   * anchor — callers pass exactly the blocks to sum). Saturating unsigned addition (no wrap).
   */
  public long totalBoostOnFragment(Iterable<PerasBoostedBlock.Point> points) {
    if (isEmpty()) {
      return 0L;
    }
    long total = 0L;
    for (PerasBoostedBlock.Point point : points) {
      total = saturatingAdd(total, weightOf(point));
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
   * A new snapshot dropping every point with slot strictly below {@code immutableTipSlot} (upstream
   * {@code prunePerasWeightSnapshot}: {@code pointSlot < slot} is too old; the Origin entry, which
   * has no slot, is dropped whenever the snapshot is pruned past genesis — it can never be
   * adoptable once any block is settled, and keeping it would pin weight forever). Callers MUST
   * pass {@code ImmutableDb}'s settled tip slot — never an earlier slot.
   */
  public PerasWeightSnapshot pruneStrictlyBefore(long immutableTipSlot) {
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

  /**
   * @deprecated renamed to {@link #pruneStrictlyBefore(long)} — behaviour was always
   *     strictly-before.
   */
  @Deprecated
  public PerasWeightSnapshot pruneAtOrBefore(long immutableTipSlot) {
    return pruneStrictlyBefore(immutableTipSlot);
  }

  /** Content hash of this snapshot (see class doc) — cheap change detection for wakeups. */
  public long fingerprint() {
    return fingerprint;
  }

  /**
   * The boosted points with weights, sorted by point (upstream {@code perasWeightSnapshotToList});
   * Origin is excluded (read it via {@link #weightOf(PerasBoostedBlock)}).
   */
  public Map<PerasBoostedBlock.Point, Long> toMap() {
    TreeMap<PerasBoostedBlock.Point, Long> out =
        new TreeMap<>(
            (a, b) -> {
              int bySlot = Long.compareUnsigned(a.slot(), b.slot());
              return bySlot != 0 ? bySlot : Arrays.compareUnsigned(a.hash(), b.hash());
            });
    // Origin is exposed via weightOf(origin); toMap carries only real points (documented above).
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
