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
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * TP-2/TP-3 (#104 follow-up): the ledger-peer DNS resolution runs on a DEDICATED platform-thread
 * pool — never the shared virtual-thread carriers, because a native {@code getAllByName} pins its
 * carrier and dead relays then starve the forge/network threads. {@code resolveAll} bounds each
 * lookup by a TIGHT per-lookup wait and the whole round by an overall deadline; the pool's fixed
 * size is the concurrency bound (no semaphore). These tests pin all four properties.
 */
final class LedgerPeerResolveAllTest {

  private static List<RelayAccessPoint> domains(int n) {
    List<RelayAccessPoint> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      out.add(new RelayAccessPoint.Domain("h" + i + ".test", 3001));
    }
    return out;
  }

  private static PeerAddress addr(RelayAccessPoint r) {
    String name = ((RelayAccessPoint.Domain) r).name(); // "h{i}.test"
    int i = Integer.parseInt(name.substring(1, name.indexOf('.')));
    try {
      return PeerAddress.of(InetAddress.getByAddress(new byte[] {10, 0, 0, (byte) i}), 3001);
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  private static void sleep(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  // TP-2: resolution runs on the dedicated dns-resolver-* PLATFORM threads — never virtual /
  // common.
  @Test
  @Timeout(10)
  void runsOnDedicatedPlatformThreads() {
    ConcurrentLinkedQueue<String> threads = new ConcurrentLinkedQueue<>();
    AtomicInteger virtualSeen = new AtomicInteger();
    DnsResolver capture =
        relay -> {
          Thread t = Thread.currentThread();
          threads.add(t.getName());
          if (t.isVirtual()) {
            virtualSeen.incrementAndGet();
          }
          return List.of(addr(relay));
        };
    Set<PeerAddress> out =
        LedgerPeerDiscovery.resolveAll(
            domains(4), capture, 5_000, 5_000, LedgerPeerDiscovery.RESOLVE_POOL);

    assertEquals(4, out.size(), "all resolved on the dedicated pool");
    assertEquals(
        0, virtualSeen.get(), "resolution must NOT run on virtual threads (the carrier pin)");
    assertTrue(
        !threads.isEmpty() && threads.stream().allMatch(n -> n.startsWith("dns-resolver-")),
        "ran on dedicated dns-resolver-* threads, was " + threads);
  }

  // TP-2: the fixed pool size is the concurrency bound (the old semaphore is gone).
  @Test
  @Timeout(10)
  void concurrencyBoundedByPoolSize() {
    AtomicInteger live = new AtomicInteger();
    AtomicInteger peak = new AtomicInteger();
    DnsResolver slow =
        relay -> {
          peak.accumulateAndGet(live.incrementAndGet(), Math::max);
          sleep(150);
          live.decrementAndGet();
          return List.of(addr(relay));
        };
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      long t0 = System.nanoTime();
      Set<PeerAddress> out = LedgerPeerDiscovery.resolveAll(domains(12), slow, 5_000, 5_000, pool);
      long ms = (System.nanoTime() - t0) / 1_000_000;

      assertEquals(12, out.size(), "all twelve resolved");
      assertTrue(peak.get() <= 4, "concurrency capped at the pool size 4, peaked at " + peak.get());
      assertTrue(
          ms < 1_400, "parallel ~ceil(12/4)*150=450ms, not serial 1800ms — was " + ms + "ms");
    } finally {
      pool.shutdownNow();
    }
  }

  // TP-3: a slow relay is dropped at the TIGHT per-lookup wait, not its full (here 5s) duration.
  @Test
  @Timeout(10)
  void perLookupTimeoutDropsTheSlowRelay() {
    DnsResolver slow5s =
        relay -> {
          sleep(5_000);
          return List.of(addr(relay));
        };
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      long t0 = System.nanoTime();
      // per-lookup 250ms (tight) ≪ the 5s resolve; round 5s (loose) — the PER-LOOKUP bound bites.
      Set<PeerAddress> out = LedgerPeerDiscovery.resolveAll(domains(1), slow5s, 250, 5_000, pool);
      long ms = (System.nanoTime() - t0) / 1_000_000;

      assertTrue(out.isEmpty(), "the slow relay is dropped");
      assertTrue(ms < 1_000, "returned ~the 250ms per-lookup wait, not 5000ms — was " + ms + "ms");
    } finally {
      pool.shutdownNow();
    }
  }

  // TP-3: the overall round deadline caps the whole batch regardless of per-lookup.
  @Test
  @Timeout(10)
  void roundDeadlineCapsTheBatch() {
    DnsResolver slow =
        relay -> {
          sleep(5_000);
          return List.of(addr(relay));
        };
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      long t0 = System.nanoTime();
      // round 300ms is the cap; per-lookup 5s (loose) — the ROUND deadline bites.
      Set<PeerAddress> out = LedgerPeerDiscovery.resolveAll(domains(8), slow, 5_000, 300, pool);
      long ms = (System.nanoTime() - t0) / 1_000_000;

      assertTrue(out.isEmpty(), "nothing finished before the deadline");
      assertTrue(
          ms < 1_200, "returned near the 300ms round deadline, not 5000ms — was " + ms + "ms");
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  @Timeout(10)
  void emptyInputYieldsEmpty() {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      assertTrue(
          LedgerPeerDiscovery.resolveAll(List.of(), r -> List.of(), 1_000, 1_000, pool).isEmpty());
    } finally {
      pool.shutdownNow();
    }
  }
}
