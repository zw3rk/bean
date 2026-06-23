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
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * #129: bound the ledger-peer DNS resolution. The old serial loop resolved ~40 sampled relays one at
 * a time, each with a 5s timeout — so a reconcile that drew many dead-DNS relays blocked up to ~200s
 * and the uninterruptible orphaned native lookups pinned ForkJoinPool carriers. {@code resolveAll}
 * resolves CONCURRENTLY under a bounded concurrency (so it never spawns N native lookups at once) and
 * an overall deadline (so a slow batch can't block past the budget). This is the fix the random-
 * sample-defeating DNS cache could not deliver on its own.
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

  @Test
  @Timeout(10)
  void resolvesConcurrentlyBoundedByMaxConcurrency() {
    AtomicInteger live = new AtomicInteger();
    AtomicInteger peak = new AtomicInteger();
    DnsResolver slow =
        relay -> {
          peak.accumulateAndGet(live.incrementAndGet(), Math::max);
          sleep(150);
          live.decrementAndGet();
          return List.of(addr(relay));
        };
    long t0 = System.nanoTime();
    Set<PeerAddress> out = LedgerPeerDiscovery.resolveAll(domains(12), slow, 5_000, 4);
    long ms = (System.nanoTime() - t0) / 1_000_000;

    assertEquals(12, out.size(), "all twelve resolved");
    assertTrue(peak.get() <= 4, "concurrency capped at 4, peaked at " + peak.get());
    assertTrue(ms < 1_400, "parallel ~ceil(12/4)*150=450ms, not serial 1800ms — was " + ms + "ms");
  }

  @Test
  @Timeout(10)
  void cutsOffAtTheOverallDeadline() {
    DnsResolver slow =
        relay -> {
          sleep(600);
          return List.of(addr(relay));
        };
    long t0 = System.nanoTime();
    // deadline 200ms ≪ the 600ms per-relay resolve: must return promptly with whatever finished,
    // never block the full 600ms.
    Set<PeerAddress> out = LedgerPeerDiscovery.resolveAll(domains(8), slow, 200, 8);
    long ms = (System.nanoTime() - t0) / 1_000_000;
    assertTrue(ms < 500, "returned near the 200ms deadline, not 600ms — was " + ms + "ms");
  }

  @Test
  @Timeout(10)
  void emptyInputYieldsEmpty() {
    assertTrue(LedgerPeerDiscovery.resolveAll(List.of(), r -> List.of(), 1_000, 4).isEmpty());
  }
}
