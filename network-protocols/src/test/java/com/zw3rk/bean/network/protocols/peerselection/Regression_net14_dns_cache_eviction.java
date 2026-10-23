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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * NET-14: the DNS cache evicts expired entries and is bounded. Without the fix every resolved
 * hostname stayed in the map for the resolver's lifetime, so unique historical relay names
 * accumulated without bound.
 */
final class Regression_net14_dns_cache_eviction {

  private static RelayAccessPoint host(String name) {
    return new RelayAccessPoint.Domain(name, 3001);
  }

  private static List<PeerAddress> oneAddr() {
    try {
      return List.of(PeerAddress.of(InetAddress.getByName("1.2.3.4"), 3001));
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  @Test
  void expiredEntriesAreEvicted() {
    AtomicLong now = new AtomicLong(0);
    CachingDnsResolver cache = new CachingDnsResolver(r -> oneAddr(), 10_000, 2_000, now::get, 64);
    cache.resolve(host("a.example"));
    cache.resolve(host("b.example"));
    assertEquals(2, cache.size(), "two distinct relays are cached");

    now.set(20_000); // past the 10 s positive TTL
    assertEquals(2, cache.evictExpired(), "both expired entries are evicted");
    assertEquals(0, cache.size(), "nothing unqueryable is retained");

    cache.resolve(host("c.example"));
    assertEquals(1, cache.size(), "a fresh lookup is cached again");
  }

  @Test
  void sizeIsBoundedByMaxEntries() {
    AtomicLong now = new AtomicLong(0);
    CachingDnsResolver cache = new CachingDnsResolver(r -> oneAddr(), 60_000, 2_000, now::get, 4);
    for (int i = 0; i < 10; i++) {
      cache.resolve(host("h" + i + ".example"));
    }
    assertTrue(
        cache.size() <= 4,
        "distinct relays never grow the cache past the cap, got " + cache.size());
  }
}
