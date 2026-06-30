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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peerselection.DnsResolveStats.Snapshot;
import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * TP-1: the timing decorator. It must record every lookup's latency + outcome into its {@link
 * DnsResolveStats} while staying a transparent pass-through — the delegate's exact result list is
 * returned unchanged. Positive (non-empty → resolved), negative (empty → empty), and timing (a
 * sleeping delegate → a latency at least the sleep) paths are all covered.
 */
final class InstrumentedDnsResolverTest {

  private static final RelayAccessPoint RELAY = new RelayAccessPoint.Domain("relay.example", 3001);

  private static List<PeerAddress> oneAddr() {
    try {
      return List.of(PeerAddress.of(InetAddress.getByName("1.2.3.4"), 3001));
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  @Test
  void nonEmptyResultIsRecordedResolvedAndPassedThroughUnchanged() {
    List<PeerAddress> delegateResult = oneAddr();
    DnsResolveStats stats = new DnsResolveStats();
    InstrumentedDnsResolver resolver = new InstrumentedDnsResolver(r -> delegateResult, stats);

    List<PeerAddress> out = resolver.resolve(RELAY);

    assertSame(delegateResult, out, "the delegate's exact list reference is returned unchanged");
    Snapshot snap = stats.snapshot();
    assertEquals(1, snap.total());
    assertEquals(1, snap.resolved());
    assertEquals(0, snap.empty());
  }

  @Test
  void emptyResultIsRecordedAsEmpty() {
    List<PeerAddress> empty = List.of();
    DnsResolveStats stats = new DnsResolveStats();
    InstrumentedDnsResolver resolver = new InstrumentedDnsResolver(r -> empty, stats);

    List<PeerAddress> out = resolver.resolve(RELAY);

    assertSame(empty, out);
    Snapshot snap = stats.snapshot();
    assertEquals(1, snap.total());
    assertEquals(0, snap.resolved());
    assertEquals(1, snap.empty());
  }

  @Test
  @Timeout(10)
  void sleepingDelegateHasItsLatencyRecorded() {
    DnsResolveStats stats = new DnsResolveStats();
    InstrumentedDnsResolver resolver =
        new InstrumentedDnsResolver(
            r -> {
              try {
                Thread.sleep(50); // ≥ 50 ms → bucket [50,100)
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return oneAddr();
            },
            stats);

    resolver.resolve(RELAY);

    Snapshot snap = stats.snapshot();
    assertEquals(1, snap.total());
    assertEquals(1, snap.resolved());
    assertTrue(
        snap.p50Millis() >= 50,
        "a 50 ms sleep must record a latency of at least 50 ms, got " + snap.p50Millis());
  }

  @Test
  void freshResolverExposesItsOwnStats() {
    InstrumentedDnsResolver resolver = new InstrumentedDnsResolver(r -> oneAddr());
    resolver.resolve(RELAY);
    assertEquals(1, resolver.stats().snapshot().total(), "the no-arg ctor records into a live stats");
  }
}
