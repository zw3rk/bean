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
package com.zw3rk.bean.index.cnt;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * A bounded, TTL'd, negative-caching store for resolved CIP-26 registry entries, keyed by subject
 * (base16 {@code policyId ‖ assetName}). The full {@code cardano-token-registry} is large, so the
 * cache must stay flat in heap: it is a bounded <b>LRU</b> — the least-recently-used subject ages
 * out once {@code maxEntries} is reached — with a per-entry <b>TTL</b> so a stale mirror value is
 * re-resolved after it expires, and a <b>negative cache</b> so a subject with no registry entry (or
 * one whose signatures don't verify) isn't re-fetched on every lookup.
 *
 * <p><b>Concurrency contract.</b> This mirrors the codebase's bounded-LRU idiom ({@code
 * SeenCache}): an access-ordered {@link LinkedHashMap} with an eldest-eviction hook, guarded by
 * {@code synchronized}. A bare {@link java.util.concurrent.ConcurrentHashMap} cannot bound itself
 * by LRU, so the confined mutable map behind a documented lock is the correct tool. Every method
 * holds the monitor; the operations are O(1) map touches, so the query-path {@link #get} lookup is
 * cheap. The clock is injectable ({@code nowNanos}) so TTL behaviour is deterministically testable.
 */
public final class Cip26MetadataCache {

  /**
   * A cached resolution: the (possibly absent) entry and the wall-clock nanos at which it expires.
   */
  private record Cached(Optional<OffChainTokenMetadata> value, long expiryNanos) {}

  private final int maxEntries;
  private final long ttlNanos;
  private final LongSupplier nowNanos;
  private final LinkedHashMap<String, Cached> map;

  /** Default: 50k entries, a 6-hour TTL, the system nanosecond clock. */
  public Cip26MetadataCache() {
    this(50_000, java.time.Duration.ofHours(6), System::nanoTime);
  }

  public Cip26MetadataCache(int maxEntries, java.time.Duration ttl, LongSupplier nowNanos) {
    if (maxEntries <= 0) {
      throw new IllegalArgumentException("maxEntries must be > 0");
    }
    this.maxEntries = maxEntries;
    this.ttlNanos = Objects.requireNonNull(ttl, "ttl").toNanos();
    if (this.ttlNanos <= 0) {
      throw new IllegalArgumentException("ttl must be > 0");
    }
    this.nowNanos = Objects.requireNonNull(nowNanos, "nowNanos");
    this.map =
        new LinkedHashMap<>(1024, 0.75f, true) { // accessOrder=true → LRU
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
            return size() > Cip26MetadataCache.this.maxEntries;
          }
        };
  }

  /**
   * The cached resolution for {@code subject}, or {@link Optional#empty()} when there is <b>no
   * fresh cache entry</b> (never cached, or expired). Note the two nested optionals: an
   * outer-present, inner-empty result is a <em>fresh negative cache hit</em> (the registry has no
   * entry) — distinct from an outer-empty <em>miss</em>. An expired entry is evicted and reported
   * as a miss.
   */
  public synchronized Optional<Optional<OffChainTokenMetadata>> get(String subject) {
    Cached cached = map.get(Objects.requireNonNull(subject, "subject"));
    if (cached == null) {
      return Optional.empty();
    }
    if (nowNanos.getAsLong() >= cached.expiryNanos()) {
      map.remove(subject); // TTL lapsed — drop and force a re-resolve
      return Optional.empty();
    }
    return Optional.of(cached.value());
  }

  /** Cache a resolution (positive or {@link Optional#empty()} negative) for {@code subject}. */
  public synchronized void put(String subject, Optional<OffChainTokenMetadata> value) {
    Objects.requireNonNull(subject, "subject");
    Objects.requireNonNull(value, "value");
    map.put(subject, new Cached(value, nowNanos.getAsLong() + ttlNanos));
  }

  /** The subjects currently cached (a snapshot) — drives a scheduled refresh. */
  public synchronized List<String> cachedSubjects() {
    return List.copyOf(map.keySet());
  }

  /** The number of cached entries (fresh or not). */
  public synchronized int size() {
    return map.size();
  }
}
