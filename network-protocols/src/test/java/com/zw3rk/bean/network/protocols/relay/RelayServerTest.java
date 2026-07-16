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
package com.zw3rk.bean.network.protocols.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.net.InetAddress;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The inbound per-IP cap must be <b>loopback-aware</b>. A genuine external source is eclipse-capped
 * at {@link RelayServer#MAX_CONNECTIONS_PER_IP} (one IP cannot monopolise the inbound surface), but
 * the reverse-SSH tunnel terminates every remote peer on {@code 127.0.0.1} — so the cap must NOT
 * throttle loopback, or our ~10 registered relays (all masquerading as one IP through the tunnel)
 * would be squeezed out.
 */
final class RelayServerTest {

  private static ChainReader emptyReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  @Test
  @Timeout(10)
  void externalIpIsEclipseCappedButTheLoopbackTunnelIsNot() throws Exception {
    try (RelayServer relay = new RelayServer(0, 2L, emptyReader())) {
      // External IP: capped at MAX_CONNECTIONS_PER_IP (the eclipse guard).
      InetAddress external = InetAddress.getByName("203.0.113.7");
      int externalAllowed = 0;
      for (int i = 0; i < RelayServer.MAX_CONNECTIONS_PER_IP + 10; i++) {
        if (relay.tryAcquireIp(external)) {
          externalAllowed++;
        }
      }
      assertEquals(
          RelayServer.MAX_CONNECTIONS_PER_IP,
          externalAllowed,
          "an external IP is capped at the per-IP eclipse limit");
      assertFalse(relay.tryAcquireIp(external), "one more from the same external IP is refused");

      // Loopback (the tunnel): NOT throttled by the per-IP cap — every attempt past the per-IP
      // limit still succeeds (bounded only by the global MAX_CONNECTIONS, far higher).
      InetAddress loopback = InetAddress.getLoopbackAddress();
      int loopbackAllowed = 0;
      int attempts = RelayServer.MAX_CONNECTIONS_PER_IP + 25;
      for (int i = 0; i < attempts; i++) {
        if (relay.tryAcquireIp(loopback)) {
          loopbackAllowed++;
        }
      }
      assertEquals(
          attempts,
          loopbackAllowed,
          "the tunnel's loopback source is not throttled by the per-IP cap");
    }
  }

  @Test
  @Timeout(10)
  void releasingAnExternalSlotReopensCapacity() throws Exception {
    try (RelayServer relay = new RelayServer(0, 2L, emptyReader())) {
      InetAddress ip = InetAddress.getByName("198.51.100.4");
      for (int i = 0; i < RelayServer.MAX_CONNECTIONS_PER_IP; i++) {
        assertTrue(relay.tryAcquireIp(ip));
      }
      assertFalse(relay.tryAcquireIp(ip), "at cap");
      relay.releaseIp(ip);
      assertTrue(relay.tryAcquireIp(ip), "a freed slot is reusable");
    }
  }

  // --- #63: the producer's inbound arrives behind a WG/SSH forwarder (every peer masked as one
  // external IP), and the global cap scales with the pool count ---

  @Test
  @Timeout(10)
  void forwardedInboundWaivesThePerIpCapForAnExternalSource() throws Exception {
    // The forwarder collapses every remote peer to one external source IP — just like loopback. So
    // with forwardedInbound set, an external IP is NO LONGER eclipse-capped at
    // MAX_CONNECTIONS_PER_IP
    // (which would squeeze out the whole forwarded surface); it is bounded only by the global cap.
    int globalCap = RelayServer.MAX_CONNECTIONS_PER_IP + 8;
    try (RelayServer relay =
        new RelayServer(
            0, 2L, emptyReader(), null, (base, peer) -> base, p -> {}, p -> {}, globalCap, true)) {
      InetAddress external = InetAddress.getByName("203.0.113.9");
      int allowed = 0;
      for (int i = 0; i < globalCap + 5; i++) {
        if (relay.tryAcquireIp(external)) {
          allowed++;
        }
      }
      assertEquals(
          globalCap,
          allowed,
          "a forwarded external source is bounded only by the global cap, not the per-IP cap");
      assertTrue(
          allowed > RelayServer.MAX_CONNECTIONS_PER_IP,
          "the per-IP eclipse cap is genuinely waived (more than MAX_CONNECTIONS_PER_IP admitted)");
    }
  }

  @Test
  @Timeout(10)
  void withoutForwardedInboundAnExternalSourceStaysEclipseCapped() throws Exception {
    // The default (forwardedInbound = false, the back-compat overload): an external IP is still
    // eclipse-capped — the producer waiver must be opt-in, never the default.
    try (RelayServer relay = new RelayServer(0, 2L, emptyReader())) {
      assertEquals(256, relay.maxConnections(), "the back-compat overload defaults the global cap");
      InetAddress external = InetAddress.getByName("203.0.113.10");
      int allowed = 0;
      for (int i = 0; i < RelayServer.MAX_CONNECTIONS_PER_IP + 10; i++) {
        if (relay.tryAcquireIp(external)) {
          allowed++;
        }
      }
      assertEquals(
          RelayServer.MAX_CONNECTIONS_PER_IP,
          allowed,
          "without the forwarder waiver an external IP is capped at the per-IP eclipse limit");
    }
  }

  @Test
  @Timeout(10)
  void theGlobalCapScalesWithThePoolCount() throws Exception {
    // FullNodeMain passes max(256, poolCount × MAX_CONNECTIONS_PER_IP): a 20-pool producer wants
    // 640, so its many registered relays (all behind the forwarder) all fit under the global cap.
    int scaled = Math.max(256, 20 * RelayServer.MAX_CONNECTIONS_PER_IP);
    try (RelayServer relay =
        new RelayServer(
            0, 2L, emptyReader(), null, (base, peer) -> base, p -> {}, p -> {}, scaled, true)) {
      assertEquals(640, relay.maxConnections(), "20 pools → a 640-connection global cap");
    }
  }

  // --- RELAY-10: the shared /64-collapse key derivation (delegated to by RelayUpstreamListener)
  // ---

  @Test
  @Timeout(10)
  void ipCapKeyCollapsesA64PrefixButKeepsIpv4Distinct() throws Exception {
    // Two IPv6 addresses in the same /64 (differing only in the 64-bit interface id) must derive
    // the SAME cap key — a single /64 allocation cannot spread across its 2⁶⁴ addresses to defeat
    // the per-source cap.
    InetAddress a = InetAddress.getByName("2001:db8:abcd:1234::1");
    InetAddress sameSixtyFour = InetAddress.getByName("2001:db8:abcd:1234:ffff:ffff:ffff:ffff");
    assertEquals(
        RelayServer.ipCapKey(a),
        RelayServer.ipCapKey(sameSixtyFour),
        "two IPv6 addresses in one /64 collapse to the same cap key");

    // A different /64 must derive a different key (independent cap bucket).
    InetAddress otherSixtyFour = InetAddress.getByName("2001:db8:abcd:5678::1");
    assertFalse(
        RelayServer.ipCapKey(a).equals(RelayServer.ipCapKey(otherSixtyFour)),
        "a different /64 derives a distinct cap key");

    // IPv4 is keyed by its exact address — two distinct IPv4s must NOT collapse together.
    InetAddress v4a = InetAddress.getByName("203.0.113.7");
    InetAddress v4b = InetAddress.getByName("203.0.113.8");
    assertEquals(v4a, RelayServer.ipCapKey(v4a), "IPv4 is keyed by its exact address");
    assertFalse(
        RelayServer.ipCapKey(v4a).equals(RelayServer.ipCapKey(v4b)),
        "two distinct IPv4 addresses stay distinct cap keys");
  }
}
