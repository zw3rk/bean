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
 * {@link RelayServer#shedExcess(int)} must shed every connection that holds a slot, including one
 * that has not registered its mux yet (here: a peer on a PROXY-expecting listener that has not sent
 * its header, so serve() is still before {@code activeMuxes.add}). Local robustness rule; there is
 * no Haskell counterpart (connection shedding is bean's memory governor, not a ledger or consensus
 * rule).
 */
final class RelayServerShedPreMuxTest {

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

  private static RelayServer proxiedRelay() throws Exception {
    return new RelayServer(
        0,
        2L,
        emptyReader(),
        null,
        (base, peer) -> base,
        peer -> {},
        peer -> {},
        RelayServer.MAX_CONNECTIONS,
        true,
        true); // expectProxyHeader: the silent peers stay before the mux is registered
  }

  @Test
  @Timeout(30)
  void shedExcessClosesConnectionsThatHoldASlotBeforeTheirMuxIsRegistered() throws Exception {
    try (RelayServer relay = proxiedRelay()) {
      relay.handshakeTimeoutMillis(120_000);
      relay.handshakeDeadlineMillis(120_000);
      relay.start();
      List<Socket> socks = new ArrayList<>();
      try {
        for (int i = 0; i < 10; i++) {
          Socket s = new Socket();
          s.connect(new InetSocketAddress("localhost", relay.port()), 2_000);
          socks.add(s);
        }
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (relay.activeConnections() < 10 && System.nanoTime() < deadline) {
          Thread.sleep(20);
        }
        assertEquals(10, relay.activeConnections(), "all 10 peers hold a slot");

        int shed = relay.shedExcess(5);
        assertEquals(5, shed, "the 5 excess pre-mux connections are shed");
        deadline = System.nanoTime() + 10_000_000_000L;
        while (relay.activeConnections() > 5 && System.nanoTime() < deadline) {
          Thread.sleep(20);
        }
        assertTrue(relay.activeConnections() <= 5, "slots released down to the target");
        assertEquals(0, relay.shedExcess(10), "at or below target sheds nothing");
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
}
