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

import java.util.Objects;
import java.util.Iterator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.function.LongSupplier;

/**
 * Per-peer token bucket bounding how much verification CPU one peer can buy (Wave P4 admission
 * step 5): each peer {@link #tryAcquire(String) acquires} one token before any subgroup/BLS/MSM
 * crypto runs; an empty bucket refuses the object pre-crypto, so a vote flood cannot starve
 * ChainSync or honest peers. Buckets start full ({@code capacity}) and refill continuously at
 * {@code refillPerSecond}; {@link #removePeer(String)} drops a bucket on disconnect so the map
 * tracks live peers only. The clock is injectable for deterministic tests. Thread-safe.
 */
public final class PerasPeerRateLimiter {

  /** Hard bound on tracked peer buckets (H-1): overflow evicts refilled-to-full buckets first,
   * then arbitrary eldest entries — the map can never grow without bound under port churn. */
  public static final int MAX_TRACKED_PEERS = 4_096;

  /** Bounded eviction sample (NEW MEDIUM-2): at most this many oldest buckets are lock-checked
   * for refilled-to-full status per overflow; the rest of the work is FIFO-head eviction. */
  private static final int EVICTION_SAMPLE = 32;

  private static final class Bucket {
    private double tokens;
    private long lastRefillNanos;

    Bucket(double tokens, long nowNanos) {
      this.tokens = tokens;
      this.lastRefillNanos = nowNanos;
    }
  }

  private final double capacity;
  private final double refillPerSecond;
  private final LongSupplier nanoTime;
  private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();
  /** Insertion order of peer keys (NEW MEDIUM-2): oldest first. Entries for buckets removed
   * via {@link #removePeer}/{@link #removePeerIfFull} become stale and are dropped lazily when
   * eviction reaches them; a key re-added later gets a fresh tail entry. */
  private final ConcurrentLinkedDeque<String> insertionOrder = new ConcurrentLinkedDeque<>();

  public PerasPeerRateLimiter(double capacity, double refillPerSecond, LongSupplier nanoTime) {
    if (!Double.isFinite(capacity) || capacity < 1 || !Double.isFinite(refillPerSecond)
        || refillPerSecond < 0) {
      throw new IllegalArgumentException(
          "capacity must be finite and >= 1, refillPerSecond finite and >= 0");
    }
    this.capacity = capacity;
    this.refillPerSecond = refillPerSecond;
    this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
  }

  /** A limiter on the monotonic clock: {@code capacity} burst, {@code refillPerSecond} steady. */
  public PerasPeerRateLimiter(double capacity, double refillPerSecond) {
    this(capacity, refillPerSecond, System::nanoTime);
  }

  /**
   * Try to spend one token for {@code peer} (refilling based on elapsed time first). Returns
   * {@code false} — spending nothing — when the bucket is empty.
   */
  public boolean tryAcquire(String peer) {
    Objects.requireNonNull(peer, "peer");
    long now = nanoTime.getAsLong();
    Bucket bucket = buckets.get(peer);
    if (bucket == null) {
      Bucket fresh = new Bucket(capacity, now);
      Bucket raced = buckets.putIfAbsent(peer, fresh);
      if (raced == null) {
        insertionOrder.addLast(peer);
        bucket = fresh;
      } else {
        bucket = raced;
      }
    }
    if (buckets.size() > MAX_TRACKED_PEERS) {
      evictOverflow(peer, now);
    }
    synchronized (bucket) {
      refill(bucket, now);
      if (bucket.tokens >= 1.0) {
        bucket.tokens -= 1.0;
        return true;
      }
      return false;
    }
  }

  /** Drop {@code peer}'s bucket (call on session end). Prefer {@link #removePeerIfFull} on
   * disconnect so a reconnecting attacker cannot reset a depleted bucket to a fresh burst. */
  public void removePeer(String peer) {
    buckets.remove(peer);
  }

  /**
   * Drop {@code peer}'s bucket only when it has refilled to full (H-1): disconnecting while
   * depleted keeps the bucket, so port churn from the same canonical host cannot buy a second
   * burst; idle eviction reclaims the entry once it refills. Returns whether it was removed.
   */
  public boolean removePeerIfFull(String peer) {
    Objects.requireNonNull(peer, "peer");
    Bucket bucket = buckets.get(peer);
    if (bucket == null) {
      return false;
    }
    long now = nanoTime.getAsLong();
    synchronized (bucket) {
      refill(bucket, now);
      if (bucket.tokens >= capacity) {
        return buckets.remove(peer, bucket);
      }
      return false;
    }
  }

  private void refill(Bucket bucket, long now) {
    long elapsed = now - bucket.lastRefillNanos;
    if (elapsed > 0) {
      bucket.tokens =
          Math.min(capacity, bucket.tokens + elapsed * refillPerSecond / 1_000_000_000.0);
      bucket.lastRefillNanos = now;
    }
  }

  /**
   * Evict until within {@link #MAX_TRACKED_PEERS} with BOUNDED work (NEW MEDIUM-2): first a
   * bounded sample of at most {@link #EVICTION_SAMPLE} oldest buckets is lock-checked and any
   * refilled-to-full one is dropped; if still over capacity, oldest (FIFO head) entries are
   * evicted fairly until within bound (never the just-added peer). Stale insertion-order
   * entries (already removed buckets) are discarded as they are passed. No full-map scan, no
   * bin-0 bias: under a Sybil/IPv6-subnet flood each overflow costs O(32) locks maximum.
   */
  private void evictOverflow(String justAdded, long now) {
    // Phase 1: bounded sample of the oldest entries, full buckets first.
    int sampled = 0;
    Iterator<String> it = insertionOrder.iterator();
    while (sampled < EVICTION_SAMPLE && it.hasNext()) {
      if (buckets.size() <= MAX_TRACKED_PEERS) {
        return;
      }
      String key = it.next();
      Bucket candidate = buckets.get(key);
      if (candidate == null) {
        it.remove(); // stale queue entry
        continue;
      }
      if (key.equals(justAdded)) {
        continue;
      }
      sampled++;
      synchronized (candidate) {
        refill(candidate, now);
        if (candidate.tokens >= capacity && buckets.remove(key, candidate)) {
          it.remove();
        }
      }
    }
    // Phase 2: FIFO eviction of the oldest entries until within bound.
    while (buckets.size() > MAX_TRACKED_PEERS) {
      String head = insertionOrder.pollFirst();
      if (head == null) {
        // Queue exhausted (races): fall back to map keys, bounded by the excess only.
        boolean removedAny = false;
        for (String key : buckets.keySet()) {
          if (buckets.size() <= MAX_TRACKED_PEERS) {
            break;
          }
          if (!key.equals(justAdded) && buckets.remove(key) != null) {
            removedAny = true;
          }
        }
        if (!removedAny) {
          return;
        }
        continue;
      }
      if (head.equals(justAdded)) {
        continue; // never evict the just-added peer; it is the tail in normal operation
      }
      buckets.remove(head);
    }
  }

  /** Live buckets (diagnostics/tests). */
  public int trackedPeers() {
    return buckets.size();
  }
}
