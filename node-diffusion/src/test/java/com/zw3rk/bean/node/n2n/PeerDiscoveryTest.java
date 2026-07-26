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
package com.zw3rk.bean.node.n2n;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Offline discovery-policy contract; no test opens a socket. */
final class PeerDiscoveryTest {

  @Test
  void peerSharedAddressesArePublicOnly() {
    assertNull(PeerDiscovery.toEndpoint(new PeerAddress.Ipv4(0x7F000001L, 3001)));
    assertNull(PeerDiscovery.toEndpoint(new PeerAddress.Ipv4(0x0A000001L, 3001)));
    assertNull(PeerDiscovery.toEndpoint(new PeerAddress.Ipv4(0xAC100001L, 3001)));
    assertNull(PeerDiscovery.toEndpoint(new PeerAddress.Ipv4(0xC0A80101L, 3001)));
    assertNull(PeerDiscovery.toEndpoint(new PeerAddress.Ipv4(0x64400001L, 3001)));
    assertNull(PeerDiscovery.toEndpoint(new PeerAddress.Ipv4(0x08080808L, 0)));
    assertNull(PeerDiscovery.toEndpoint(new PeerAddress.Ipv4(0x08080808L, 32768)));
    assertNull(PeerDiscovery.toEndpoint(new PeerAddress.Ipv4(0x08080808L, 49152)));
    assertEquals(
        new PeerEndpoint("8.8.8.8", 3001),
        PeerDiscovery.toEndpoint(new PeerAddress.Ipv4(0x08080808L, 3001)));
  }

  @Test
  void directDiscoveryKeepsSeedsFirstAndDeduplicates() {
    PeerEndpoint a = endpoint("a", 1);
    PeerEndpoint b = endpoint("b", 2);
    PeerEndpoint c = endpoint("c", 3);
    PeerDiscovery.Query query =
        (seed, magic, amount, timeout) -> seed.equals(a) ? List.of(b, c, c) : List.of(a, c);

    assertEquals(List.of(a, b, c), PeerDiscovery.discover(List.of(a, b), 42, 30, query));
  }

  @Test
  void transitiveDiscoveryIsSeedFirstDeduplicatedAndTargetBounded() {
    PeerEndpoint a = endpoint("a", 1);
    PeerEndpoint b = endpoint("b", 2);
    PeerEndpoint c = endpoint("c", 3);
    PeerEndpoint d = endpoint("d", 4);
    PeerEndpoint e = endpoint("e", 5);
    Map<PeerEndpoint, List<PeerEndpoint>> graph =
        Map.of(a, List.of(c, d), b, List.of(c), c, List.of(e), d, List.of(e));

    List<PeerEndpoint> found =
        PeerDiscovery.discoverTransitive(
            List.of(a, b),
            42,
            300,
            4,
            321,
            (seed, magic, amount, timeout) -> graph.getOrDefault(seed, List.of()));

    assertEquals(List.of(a, b, c, d), found);
    assertEquals(4, found.size());
  }

  @Test
  void requestsClampToWord8AndUseSeedThenTransitiveTimeouts() {
    PeerEndpoint seed = endpoint("seed", 1);
    PeerEndpoint child = endpoint("child", 2);
    List<String> calls = java.util.Collections.synchronizedList(new ArrayList<>());
    PeerDiscovery.Query query =
        (peer, magic, amount, timeout) -> {
          calls.add(peer + "|" + amount + "|" + timeout);
          return peer.equals(seed) ? List.of(child) : List.of();
        };

    PeerDiscovery.discoverTransitive(List.of(seed), 42, 999, 3, 321, query);

    assertEquals(List.of("seed:3001|255|15000", "child:3002|255|321"), calls);
  }

  @Test
  void interruptionStopsParallelExpansionAndPreservesTheInterrupt() throws Exception {
    PeerEndpoint seed = endpoint("seed", 1);
    PeerEndpoint child = endpoint("child", 2);
    CountDownLatch childStarted = new CountDownLatch(1);
    CountDownLatch childStopped = new CountDownLatch(1);
    AtomicBoolean workerInterrupted = new AtomicBoolean();
    PeerDiscovery.Query query =
        (peer, magic, amount, timeout) -> {
          if (peer.equals(seed)) {
            return List.of(child);
          }
          childStarted.countDown();
          try {
            Thread.sleep(30_000);
          } catch (InterruptedException e) {
            workerInterrupted.set(true);
            Thread.currentThread().interrupt();
          } finally {
            childStopped.countDown();
          }
          return List.of(endpoint("late", 3));
        };
    AtomicReference<List<PeerEndpoint>> result = new AtomicReference<>();
    AtomicBoolean callerInterrupted = new AtomicBoolean();
    Thread caller =
        Thread.ofVirtual()
            .start(
                () -> {
                  result.set(
                      PeerDiscovery.discoverTransitive(List.of(seed), 42, 30, 5, 321, query));
                  callerInterrupted.set(Thread.currentThread().isInterrupted());
                });

    assertTrue(childStarted.await(5, TimeUnit.SECONDS));
    caller.interrupt();
    caller.join(5_000);

    assertFalse(caller.isAlive());
    assertEquals(List.of(seed, child), result.get());
    assertTrue(callerInterrupted.get());
    assertTrue(childStopped.await(5, TimeUnit.SECONDS));
    assertTrue(workerInterrupted.get());
  }

  private static PeerEndpoint endpoint(String host, int suffix) {
    return new PeerEndpoint(host, 3000 + suffix);
  }
}
