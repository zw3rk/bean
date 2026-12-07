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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * #129: the ledger-peer governor re-resolves ~40 sampled relays every reconcile (60s), and the
 * timed-out native lookups are uninterruptible — so re-hammering the same (often dead) hosts every
 * cycle accumulates orphaned native threads / pinned carriers, adding memory pressure that
 * contributes to the whole-JVM forge stalls. {@link CachingDnsResolver} caches each relay's
 * resolution with a TTL (a shorter negative TTL for dead/empty relays so they're retried
 * periodically but not every cycle), collapsing repeated lookups. Clock-injected for determinism.
 */
final class CachingDnsResolverTest {

  private static RelayAccessPoint host(String name) {
    return new RelayAccessPoint.Domain(name, 3001);
  }

  private static List<PeerAddress> oneAddr(int port) {
    try {
      return List.of(PeerAddress.of(InetAddress.getByName("1.2.3.4"), port));
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  @Test
  void positiveResultIsCachedWithinTtl_delegateCalledOnce() {
    AtomicInteger calls = new AtomicInteger();
    AtomicLong now = new AtomicLong(0);
    DnsResolver underlying =
        r -> {
          calls.incrementAndGet();
          return oneAddr(3001);
        };
    CachingDnsResolver cache = new CachingDnsResolver(underlying, 10_000, 2_000, now::get);

    assertEquals(1, cache.resolve(host("a.example")).size());
    now.set(5_000); // within the 10s positive TTL
    cache.resolve(host("a.example"));
    cache.resolve(host("a.example"));
    assertEquals(1, calls.get(), "cached within TTL — underlying resolver hit once");
  }

  @Test
  void positiveEntryRefreshesAfterTtl() {
    AtomicInteger calls = new AtomicInteger();
    AtomicLong now = new AtomicLong(0);
    DnsResolver underlying =
        r -> {
          calls.incrementAndGet();
          return oneAddr(3001);
        };
    CachingDnsResolver cache = new CachingDnsResolver(underlying, 10_000, 2_000, now::get);

    cache.resolve(host("a.example"));
    now.set(11_000); // past the positive TTL
    cache.resolve(host("a.example"));
    assertEquals(2, calls.get(), "re-resolved after positive TTL expiry");
  }

  @Test
  void emptyResultUsesShorterNegativeTtl_notRehammeredEachCycle() {
    AtomicInteger calls = new AtomicInteger();
    AtomicLong now = new AtomicLong(0);
    DnsResolver dead = r -> {
      calls.incrementAndGet();
      return List.of(); // a dead/slow relay
    };
    CachingDnsResolver cache = new CachingDnsResolver(dead, 10_000, 2_000, now::get);

    cache.resolve(host("dead.example"));
    now.set(1_500); // within the 2s negative TTL — must NOT re-resolve the dead host
    cache.resolve(host("dead.example"));
    assertEquals(1, calls.get(), "dead relay cached negative within negative TTL");

    now.set(2_500); // past the negative TTL — retried
    cache.resolve(host("dead.example"));
    assertEquals(2, calls.get(), "dead relay retried after negative TTL");
  }

  @Test
  void differentRelaysCachedIndependently() {
    AtomicInteger calls = new AtomicInteger();
    DnsResolver underlying =
        r -> {
          calls.incrementAndGet();
          return oneAddr(3001);
        };
    CachingDnsResolver cache = new CachingDnsResolver(underlying, 10_000, 2_000, () -> 0L);

    cache.resolve(host("a.example"));
    cache.resolve(host("b.example"));
    cache.resolve(host("a.example")); // cached
    assertEquals(2, calls.get(), "two distinct hosts resolved; the repeat is cached");
  }

  // --- TP-1: cache hit/miss counters --------------------------------------------------------

  @Test
  void freshCacheHasZeroHitsMissesAndHitRate() {
    CachingDnsResolver cache =
        new CachingDnsResolver(r -> oneAddr(3001), 10_000, 2_000, () -> 0L);
    CachingDnsResolver.CacheStats stats = cache.cacheStats();

    assertEquals(0, stats.hits());
    assertEquals(0, stats.misses());
    assertEquals(0.0, stats.hitRate(), "hit rate is 0 when nothing has been looked up");
  }

  @Test
  void aMissThenAHitUpdateTheCountersAndHitRate() {
    AtomicLong now = new AtomicLong(0);
    CachingDnsResolver cache =
        new CachingDnsResolver(r -> oneAddr(3001), 10_000, 2_000, now::get);

    cache.resolve(host("a.example")); // cold → miss
    now.set(5_000); // still within the positive TTL
    cache.resolve(host("a.example")); // fresh → hit

    CachingDnsResolver.CacheStats stats = cache.cacheStats();
    assertEquals(1, stats.hits());
    assertEquals(1, stats.misses());
    assertEquals(0.5, stats.hitRate(), "1 hit of 2 lookups → 0.5");
  }

  @Test
  void anExpiredEntryReResolvesAndCountsAsAMiss() {
    AtomicLong now = new AtomicLong(0);
    CachingDnsResolver cache =
        new CachingDnsResolver(r -> oneAddr(3001), 10_000, 2_000, now::get);

    cache.resolve(host("a.example")); // miss
    now.set(11_000); // past the positive TTL → re-resolve, another miss
    cache.resolve(host("a.example"));

    CachingDnsResolver.CacheStats stats = cache.cacheStats();
    assertEquals(0, stats.hits(), "an expired entry is not a hit");
    assertEquals(2, stats.misses());
    assertEquals(0.0, stats.hitRate());
  }

  @Test
  void negativeCachedEntryServedWithinTtlCountsAsAHit() {
    AtomicLong now = new AtomicLong(0);
    CachingDnsResolver cache =
        new CachingDnsResolver(r -> List.of(), 10_000, 2_000, now::get);

    cache.resolve(host("dead.example")); // miss (empty result, negative TTL)
    now.set(1_000); // within the 2s negative TTL → hit, even though the result is empty
    cache.resolve(host("dead.example"));

    CachingDnsResolver.CacheStats stats = cache.cacheStats();
    assertEquals(1, stats.hits(), "a fresh negative entry is still a cache hit");
    assertEquals(1, stats.misses());
  }

  // AD116 (-) and regression: the returned list is immutable, so a caller cannot poison the cache.
  @Test
  void returnedListIsImmutableOnMissAndOnHit() {
    AtomicLong now = new AtomicLong(0);
    java.util.ArrayList<PeerAddress> mutable = new java.util.ArrayList<>(oneAddr(3001));
    CachingDnsResolver cache = new CachingDnsResolver(r -> mutable, 10_000, 2_000, now::get);
    List<PeerAddress> miss = cache.resolve(host("a.example"));
    assertThrows(UnsupportedOperationException.class, miss::clear);
    List<PeerAddress> hit = cache.resolve(host("a.example"));
    assertThrows(UnsupportedOperationException.class, hit::clear);
    mutable.clear(); // the delegate's own list changing afterwards does not touch the entry
    assertEquals(1, cache.resolve(host("a.example")).size());
  }

  // AD116 (+): contents are unchanged by the copy.
  @Test
  void returnedListHasTheResolvedContents() {
    CachingDnsResolver cache =
        new CachingDnsResolver(r -> oneAddr(3005), 10_000, 2_000, new AtomicLong()::get);
    assertEquals(oneAddr(3005), cache.resolve(host("b.example")));
  }
}
