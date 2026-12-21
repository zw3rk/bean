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
    if (capacity < 1 || refillPerSecond < 0) {
      throw new IllegalArgumentException("capacity must be >= 1 and refillPerSecond >= 0");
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
    synchronized (bucket) {
      long elapsed = now - bucket.lastRefillNanos;
      if (elapsed > 0) {
        bucket.tokens = Math.min(capacity, bucket.tokens + elapsed * refillPerSecond / 1_000_000_000.0);
        bucket.lastRefillNanos = now;
      }
      if (bucket.tokens >= 1.0) {
        bucket.tokens -= 1.0;
        return true;
      }
      return false;
    }
  }

  /** Drop {@code peer}'s bucket (call on session end). */
  public void removePeer(String peer) {
    buckets.remove(peer);
  }

  /** Live buckets (diagnostics/tests). */
  public int trackedPeers() {
    return buckets.size();
  }
}
