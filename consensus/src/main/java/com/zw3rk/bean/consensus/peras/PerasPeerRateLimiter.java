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
import java.util.concurrent.ConcurrentHashMap;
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
    Bucket bucket = buckets.computeIfAbsent(peer, p -> new Bucket(capacity, now));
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

  /** Evict until within {@link #MAX_TRACKED_PEERS}: refilled-to-full buckets first (never the
   * just-added peer), then arbitrary entries as a last resort. */
  private void evictOverflow(String justAdded, long now) {
    for (String key : buckets.keySet()) {
      if (buckets.size() <= MAX_TRACKED_PEERS) {
        return;
      }
      if (key.equals(justAdded)) {
        continue;
      }
      Bucket candidate = buckets.get(key);
      if (candidate == null) {
        continue;
      }
      synchronized (candidate) {
        refill(candidate, now);
        if (candidate.tokens >= capacity) {
          buckets.remove(key, candidate);
        }
      }
    }
    while (buckets.size() > MAX_TRACKED_PEERS) {
      boolean removedAny = false;
      for (String key : buckets.keySet()) {
        if (key.equals(justAdded)) {
          continue;
        }
        buckets.remove(key);
        removedAny = true;
        break;
      }
      if (!removedAny) {
        return;
      }
    }
  }

  /** Live buckets (diagnostics/tests). */
  public int trackedPeers() {
    return buckets.size();
  }
}
