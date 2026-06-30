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
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.DatagramChannel;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * TP-4's core property: a non-responding DNS server is cancelled by the deadline — the {@link
 * java.nio.channels.DatagramChannel}/{@link java.nio.channels.Selector} are closed, with <b>no
 * lingering thread</b> (unlike {@link SystemDnsResolver}, which abandons an uninterruptible native
 * lookup on a pinned virtual thread). The resolver returns within the budget via the fallback.
 */
final class NonBlockingDnsResolverTimeoutTest {

  /** A fallback that records how often it was asked, returning a fixed sentinel address. */
  private static final class RecordingFallback implements DnsResolver {
    final AtomicInteger calls = new AtomicInteger();
    final List<PeerAddress> sentinel = List.of(PeerAddress.of(InetAddress.getLoopbackAddress(), 9));

    @Override
    public List<PeerAddress> resolve(RelayAccessPoint relay) {
      calls.incrementAndGet();
      return sentinel;
    }
  }

  /** A loopback UDP socket that is bound but never reads — every query to it simply times out. */
  private static DatagramChannel blackhole() throws Exception {
    DatagramChannel ch = DatagramChannel.open();
    ch.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
    return ch;
  }

  private static Supplier<List<InetSocketAddress>> pointingAt(DatagramChannel blackhole)
      throws Exception {
    int port = ((InetSocketAddress) blackhole.getLocalAddress()).getPort();
    List<InetSocketAddress> servers =
        List.of(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
    return () -> servers;
  }

  @Test
  @Timeout(15)
  void timesOutToFallbackWithinBudget() throws Exception {
    int timeoutMillis = 200;
    try (DatagramChannel blackhole = blackhole()) {
      RecordingFallback fallback = new RecordingFallback();
      NonBlockingDnsResolver resolver =
          new NonBlockingDnsResolver(timeoutMillis, fallback, pointingAt(blackhole));

      long start = System.nanoTime();
      List<PeerAddress> result =
          resolver.resolve(new RelayAccessPoint.Domain("dead.example", 3001));
      long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;

      assertEquals(fallback.sentinel, result, "an unanswered lookup falls back to the delegate");
      assertEquals(1, fallback.calls.get(), "the name is delegated exactly once");
      // The A and AAAA lookups each spend ~timeout against the blackhole, so ~2x budget total;
      // the point is it RETURNS (no indefinite block) and that it actually waited the budget.
      assertTrue(elapsedMillis >= 150, "the resolver waited its deadline, not failed instantly");
      assertTrue(
          elapsedMillis < 2_000,
          "the resolver returns shortly after the deadline, never hangs (was "
              + elapsedMillis
              + ")");
    }
  }

  @Test
  @Timeout(20)
  void repeatedTimeoutsDoNotLeakThreads() throws Exception {
    try (DatagramChannel blackhole = blackhole()) {
      RecordingFallback fallback = new RecordingFallback();
      NonBlockingDnsResolver resolver =
          new NonBlockingDnsResolver(80, fallback, pointingAt(blackhole));

      int before = ManagementFactory.getThreadMXBean().getThreadCount();
      for (int i = 0; i < 8; i++) {
        // Each call closes its channel/selector on timeout; nothing must accumulate.
        assertEquals(
            fallback.sentinel, resolver.resolve(new RelayAccessPoint.Domain("dead.example", 3001)));
      }
      int after = ManagementFactory.getThreadMXBean().getThreadCount();

      // The UDP path runs synchronously on the caller — it spawns NO thread, so repeated cancelled
      // lookups cannot grow the platform-thread count (the orphan-thread class TP-4 eliminates).
      assertTrue(
          after <= before + 2,
          "no lingering threads from cancelled lookups (before="
              + before
              + " after="
              + after
              + ")");
    }
  }
}
