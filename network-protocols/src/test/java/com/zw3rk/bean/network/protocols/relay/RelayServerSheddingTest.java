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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The RelayServer is the memory governor's actuator on a 256 MB microVM: under RSS pressure the
 * governor lowers the effective inbound cap AND actively sheds the excess so the freed
 * per-connection native socket + mux buffers (the dominant off-heap driver) are released now, not
 * merely capped for future accepts. These tests pin that contract: {@link
 * RelayServer#shedExcess(int)} closes live connections down to the target, and {@link
 * RelayServer#setEffectiveMaxConnections(int)} holds the serving surface at/below the dynamic cap.
 */
final class RelayServerSheddingTest {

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

  private static void awaitAtLeast(RelayServer relay, int n) throws InterruptedException {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (relay.activeConnections() < n && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
  }

  private static void awaitAtMost(RelayServer relay, int n) throws InterruptedException {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (relay.activeConnections() > n && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
  }

  @Test
  @Timeout(30)
  void shedExcessClosesLiveConnectionsDownToTheTarget() throws Exception {
    try (RelayServer relay = new RelayServer(0, 2L, emptyReader())) {
      // The silent peers below must stay "active" for the whole test. By default the relay reaps a
      // silent pre-handshake peer after handshakeTimeoutMillis (10 s) — exactly as long as
      // awaitAtLeast waits — so under host load the first peer could be reaped before the 20th was
      // counted. The reaper is not under test here; hold it well past the test's 30 s timeout.
      relay.handshakeTimeoutMillis(120_000);
      relay.handshakeDeadlineMillis(120_000);
      relay.start();
      int port = relay.port();
      List<Socket> socks = new ArrayList<>();
      try {
        // Open 20 loopback peers (loopback waives the per-IP cap). Each connects and stays silent —
        // serve() registers its mux + holds a slot through the handshake window, so they are
        // "active".
        for (int i = 0; i < 20; i++) {
          Socket s = new Socket();
          s.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
          socks.add(s);
        }
        awaitAtLeast(relay, 20);
        assertEquals(20, relay.activeConnections(), "all 20 loopback peers are being served");

        // The governor's actuator: shed down to 5 → close 15 live connections NOW.
        int shed = relay.shedExcess(5);
        assertTrue(shed >= 14, "shed ~15 (allow a one-connection accept race): " + shed);
        awaitAtMost(relay, 5);
        assertTrue(
            relay.activeConnections() <= 5, "serving surface actively reduced to the target");

        // Shedding at/below the current count is a no-op (never closes below the target).
        assertEquals(0, relay.shedExcess(10), "target above current count sheds nothing");
      } finally {
        for (Socket s : socks) {
          try {
            s.close();
          } catch (Exception ignored) {
            // best-effort
          }
        }
      }
    }
  }

  @Test
  @Timeout(10)
  void effectiveCapDefaultsToTheGlobalCapAndClampsToItsBounds() throws Exception {
    try (RelayServer relay = new RelayServer(0, 2L, emptyReader())) {
      assertEquals(
          RelayServer.MAX_CONNECTIONS,
          relay.effectiveMaxConnections(),
          "effective cap starts at the global ceiling");
      relay.setEffectiveMaxConnections(32);
      assertEquals(32, relay.effectiveMaxConnections());
      relay.setEffectiveMaxConnections(0);
      assertEquals(1, relay.effectiveMaxConnections(), "clamped to a floor of 1");
      relay.setEffectiveMaxConnections(999_999);
      assertEquals(
          RelayServer.MAX_CONNECTIONS,
          relay.effectiveMaxConnections(),
          "never above the hard global cap");
    }
  }
}
