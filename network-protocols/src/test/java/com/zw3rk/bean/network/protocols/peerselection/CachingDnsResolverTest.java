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
}
