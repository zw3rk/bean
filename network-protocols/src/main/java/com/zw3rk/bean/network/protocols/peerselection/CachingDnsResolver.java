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
package com.zw3rk.bean.network.protocols.peerselection;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * #129: a TTL cache over a {@link DnsResolver}. The ledger-peer governor re-samples ~40 relays
 * every reconcile (60s) and resolves each — and a timed-out native {@code getAllByName} is
 * <b>uninterruptible</b>, so re-hammering the same (often dead) hosts every cycle accumulates
 * orphaned native lookups / pinned carriers, adding the memory pressure that contributes to the
 * whole-JVM forge stalls. Caching collapses repeated lookups: a resolved host is reused for {@code
 * positiveTtlMillis}; a dead/empty one for a <b>shorter</b> {@code negativeTtlMillis} (so it is
 * retried periodically — picking up a relay that comes back / re-registers — but not every cycle).
 * Thread-safe; clock-injected for deterministic tests.
 *
 * <p>The TTL keeps discovery fresh enough that a newly-registered relay is picked up within {@code
 * positiveTtlMillis} (DNS does not change faster than that for peer discovery).
 */
public final class CachingDnsResolver implements DnsResolver {

  private record Entry(List<PeerAddress> addresses, long expiresAtMillis) {}

  /**
   * NET-14: hard bound on distinct cached relays. Relay hostnames churn over a node's lifetime
   * (re-registrations, retired pools), and entries for hosts that are never queried again were
   * retained forever, so the map grew monotonically. 4096 is far above the ~40 relays sampled per
   * reconcile while bounding retention to a few hundred KiB.
   */
  public static final int DEFAULT_MAX_ENTRIES = 4096;

  private final DnsResolver delegate;
  private final long positiveTtlMillis;
  private final long negativeTtlMillis;
  private final LongSupplier clock;
  private final int maxEntries;
  private final Map<RelayAccessPoint, Entry> cache = new ConcurrentHashMap<>();

  // TP-1: cache effectiveness counters. A hit is a fresh-within-TTL entry served without touching
  // the delegate (positive or negative); a miss is a delegate lookup (cold or expired). Lock-light
  // atomics so they add nothing to the hot path; surfaced via cacheStats() for periodic emit.
  private final AtomicLong hits = new AtomicLong();
  private final AtomicLong misses = new AtomicLong();

  /** A point-in-time view of cache effectiveness: hit/miss counts and the derived hit rate. */
  public record CacheStats(long hits, long misses) {
    /**
     * Fraction of lookups served from cache in {@code [0,1]}; 0 when nothing has been looked up.
     */
    public double hitRate() {
      long total = hits + misses;
      return total == 0 ? 0.0 : (double) hits / total;
    }
  }

  public CachingDnsResolver(
      DnsResolver delegate, long positiveTtlMillis, long negativeTtlMillis, LongSupplier clock) {
    this(delegate, positiveTtlMillis, negativeTtlMillis, clock, DEFAULT_MAX_ENTRIES);
  }

  public CachingDnsResolver(
      DnsResolver delegate,
      long positiveTtlMillis,
      long negativeTtlMillis,
      LongSupplier clock,
      int maxEntries) {
    if (maxEntries < 1) {
      throw new IllegalArgumentException("maxEntries must be positive");
    }
    this.delegate = delegate;
    this.positiveTtlMillis = positiveTtlMillis;
    this.negativeTtlMillis = negativeTtlMillis;
    this.clock = clock;
    this.maxEntries = maxEntries;
  }

  @Override
  public List<PeerAddress> resolve(RelayAccessPoint relay) {
    long now = clock.getAsLong();
    Entry cached = cache.get(relay);
    if (cached != null && now < cached.expiresAtMillis()) {
      hits.incrementAndGet();
      return cached.addresses();
    }
    misses.incrementAndGet();
    // AD116: an immutable copy, so a caller sorting/filtering the list it gets back cannot poison
    // the cached entry.
    List<PeerAddress> fresh = List.copyOf(delegate.resolve(relay));
    long ttl = fresh.isEmpty() ? negativeTtlMillis : positiveTtlMillis;
    // NET-14: a miss is already paying for a (possibly uninterruptible native) lookup, so a
    // full expired-sweep here is negligible — and it keeps dead hostnames from accumulating.
    evictExpired(now);
    if (cache.size() >= maxEntries) {
      // Nothing expired (or nothing was cached): drop one entry rather than grow past the
      // cap. Any dropped hot entry is simply re-resolved on next use.
      var it = cache.keySet().iterator();
      if (it.hasNext()) {
        cache.remove(it.next());
      }
    }
    cache.put(relay, new Entry(fresh, now + ttl));
    return fresh;
  }

  /**
   * Remove entries whose TTL has passed as of the injected clock. Returns the evicted count. Called
   * on every cache miss; tests drive it directly with a controlled clock.
   */
  public int evictExpired() {
    return evictExpired(clock.getAsLong());
  }

  private int evictExpired(long now) {
    int before = cache.size();
    cache.entrySet().removeIf(e -> now >= e.getValue().expiresAtMillis());
    return before - cache.size();
  }

  /** Current number of cached relays (bounded by the configured max entries). */
  public int size() {
    return cache.size();
  }

  /** A best-effort snapshot of cache hit/miss counters and the derived hit rate (TP-1). */
  public CacheStats cacheStats() {
    return new CacheStats(hits.get(), misses.get());
  }
}
