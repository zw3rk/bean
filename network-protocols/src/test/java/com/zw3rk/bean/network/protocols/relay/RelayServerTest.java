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
}
