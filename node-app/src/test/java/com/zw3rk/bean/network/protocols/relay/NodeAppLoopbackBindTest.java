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
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The helper binds loopback only, and the address it reports is the one a client can dial. */
class NodeAppLoopbackBindTest {

  @Test
  void theListenerIsBoundToLoopbackAndTheReportedAddressIsDialable() throws Exception {
    try (var server = NodeAppLoopbackBind.serverSocket()) {
      assertTrue(server.getInetAddress().isLoopbackAddress(), "bound to a loopback address");
      assertEquals(NodeAppLoopbackBind.address(), server.getInetAddress(), "the reported address");
      assertEquals(NodeAppLoopbackBind.host(), server.getInetAddress().getHostAddress());
      try (Socket client = new Socket(NodeAppLoopbackBind.host(), server.getLocalPort());
          Socket accepted = server.accept()) {
        assertEquals(client.getLocalPort(), accepted.getPort(), "the dial reached this listener");
      }
    }
  }

  @Test
  void aRelayOnTheHelperAcceptsADialAtTheReportedAddress() throws Exception {
    ChainReader empty =
        new ChainReader() {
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
    try (RelayServer relay = NodeAppLoopbackBind.relay(2L, empty);
        Socket client = new Socket()) {
      client.connect(NodeAppLoopbackBind.address(relay.port()), 5_000);
      assertTrue(client.isConnected());
      assertEquals(
          NodeAppLoopbackBind.address(), client.getInetAddress(), "dialled the reported address");
    }
  }
}
