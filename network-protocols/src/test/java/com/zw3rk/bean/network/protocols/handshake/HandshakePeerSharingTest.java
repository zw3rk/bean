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
package com.zw3rk.bean.network.protocols.handshake;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The peer-sharing handshake overloads: the negotiated VersionData carries the advertised value.
 */
final class HandshakePeerSharingTest {

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  private int negotiate(int clientPeerSharing, int serverPeerSharing)
      throws IOException, InterruptedException {
    long magic = 2L;
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    Thread server =
        Thread.ofVirtual()
            .start(
                () ->
                    HandshakeServer.respond(
                        serverMux.responderChannel(MiniProtocolId.HANDSHAKE),
                        magic,
                        serverPeerSharing));
    HandshakeResult result =
        HandshakeClient.negotiate(
            clientMux.channel(MiniProtocolId.HANDSHAKE),
            magic,
            Handshake.MIN_VERSION,
            HandshakeClient.MAX_VERSION,
            /* initiatorOnly= */ false,
            clientPeerSharing);
    server.join();
    // The peer's Accepted echoes the peer's (server's) advertised peer-sharing value.
    return assertInstanceOf(HandshakeResult.Accepted.class, result).data().peerSharing();
  }

  @Test
  @Timeout(15)
  void enabledOnBothSidesNegotiatesEnabled() throws IOException, InterruptedException {
    assertEquals(
        Handshake.PEER_SHARING_ENABLED,
        negotiate(Handshake.PEER_SHARING_ENABLED, Handshake.PEER_SHARING_ENABLED));
  }

  @Test
  @Timeout(15)
  void peerWithSharingDisabledIsReported() throws IOException, InterruptedException {
    assertEquals(
        Handshake.PEER_SHARING_DISABLED,
        negotiate(Handshake.PEER_SHARING_ENABLED, Handshake.PEER_SHARING_DISABLED));
  }
}
