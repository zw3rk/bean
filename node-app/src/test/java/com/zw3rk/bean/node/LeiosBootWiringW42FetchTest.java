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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSource;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The CertRB sweep and the boot replay both call {@link LeiosBootWiring#fetchClosureAt}. Under
 * armed W42 that request is a W42 {@code BlockRequest} ({@code 82 01}). Unarmed, it stays {@code 82
 * 00}.
 */
final class LeiosBootWiringW42FetchTest {

  private static final long MAGIC = 164L;
  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  @BeforeEach
  void unarmed() {
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
  }

  @AfterEach
  void disarm() {
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
  }

  @Test
  @Timeout(20)
  void armedW42SweepRequestsStartWithTheW42BlockRequest() throws Exception {
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    LeiosPrototype.arm(LeiosPrototype.W42);
    byte[] request = firstFetchRequest();
    assertTrue(request.length >= 2, Arrays.toString(request));
    assertEquals((byte) 0x82, request[0]);
    assertEquals((byte) 0x01, request[1]);
  }

  @Test
  @Timeout(20)
  void anUnarmedSweepStaysOnTheW36BlockRequest() throws Exception {
    byte[] request = firstFetchRequest();
    assertTrue(request.length >= 2, Arrays.toString(request));
    assertEquals((byte) 0x82, request[0]);
    assertEquals((byte) 0x00, request[1]);
  }

  private static byte[] firstFetchRequest() throws Exception {
    AtomicReference<byte[]> seen = new AtomicReference<>();
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Thread.ofVirtual()
          .start(
              () -> {
                try (Socket socket = listener.accept()) {
                  Mux mux =
                      new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
                  mux.start();
                  HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC);
                  seen.set(
                      mux.responderChannel(
                              com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch
                                  .MINI_PROTOCOL_ID)
                          .receiveItem());
                } catch (Exception ended) {
                  // the client times out after the request is recorded
                }
              });
      byte[] hash = new byte[32];
      Arrays.fill(hash, (byte) 0xAB);
      LeiosBootWiring.fetchClosureAt(
          new LeiosClosureSource("127.0.0.1", listener.getLocalPort(), MAGIC),
          new DemoPoint(9, hash),
          new LeiosRelayStore(),
          500_000_000L,
          epoch -> PARAMS,
          EpochSchedule.fromGenesis(86_400));
    }
    byte[] request = seen.get();
    assertTrue(request != null, "the sweep dial sent no LeiosFetch request");
    return request;
  }
}
