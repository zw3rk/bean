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
package com.zw3rk.bean.network.protocols.peerselection.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.peerselection.MuxConnectionManager;
import com.zw3rk.bean.network.protocols.peerselection.PeerConnection;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharing;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * N-PS (2026-09-18 review, Low; owner decision 2026-09-26: match upstream): a peer that answers
 * MsgShareRequest with more addresses than were asked for is violating the protocol.
 * ouroboros-network's {@code peerSharingClient} throws {@code PeerSharingProtocolViolation}, and
 * the exception closes the connection. {@link MuxConnectionManager}'s {@code sharePeers} used to
 * keep the first {@code amount} and leave the connection up; it must drop it.
 *
 * <p>The peer here is a real N2N responder over loopback TCP. It observes the close as the end of
 * its own mux: its next receive throws instead of blocking.
 */
final class Regression_n_ps_oversize_reply_closes_connection {

  private static final long MAGIC = 42;

  private static PeerAddress addr(int i) {
    return new PeerAddress.Ipv4(0x01010100L + i, 3000 + i);
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void anOversizeReplyYieldsNoPeersAndClosesTheConnection() throws Exception {
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      PeerAddress target = new PeerAddress.Ipv4(0x7F000001L, listener.getLocalPort());
      var manager = new MuxConnectionManager(MAGIC, 5_000);
      var connection = new AtomicReference<PeerConnection>();
      Thread client =
          Thread.ofVirtual().start(() -> connection.set(manager.connect(target).orElseThrow()));

      try (Socket socket = listener.accept()) {
        Mux peer = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        peer.start();
        HandshakeResult handshake =
            HandshakeServer.respond(
                peer.responderChannel(MiniProtocolId.HANDSHAKE),
                MAGIC,
                Handshake.MIN_VERSION,
                HandshakeClient.MAX_VERSION,
                Handshake.PEER_SHARING_ENABLED);
        assertInstanceOf(HandshakeResult.Accepted.class, handshake);
        client.join();

        MuxChannel responder = peer.responderChannel(MiniProtocolId.PEER_SHARING);
        CompletableFuture<List<PeerAddress>> shared =
            CompletableFuture.supplyAsync(
                () -> connection.get().sharePeers(2), task -> Thread.ofVirtual().start(task));
        assertInstanceOf(
            PeerSharing.Request.ShareRequest.class, responder.receive(PeerSharing::decodeRequest));
        responder.send(PeerSharing.sharePeers(List.of(addr(1), addr(2), addr(3))));
        assertEquals(List.of(), shared.join(), "a violating reply yields no peers");

        assertThrows(
            MuxException.class,
            () -> responder.receive(PeerSharing::decodeRequest),
            "the violating peer's connection must be closed");
        assertTrue(peer.isClosed());
        peer.close();
      }
    }
  }
}
