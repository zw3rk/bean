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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.VersionData;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharing;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * F1: a PeerSharing reply that carries one unusable address (port 0, which {@code
 * PeerDeliveryObserver.Peer} refuses) must not discard the usable addresses beside it. The wire
 * reader accepts the port; the link drops only the bad entry. The rule is ouroboros-network's
 * peer-sharing handling (not in the cardano-ledger pin a8202cd7f3 or conway-1.22.1.0): an address
 * the node cannot dial is skipped, the reply stays within the requested amount, and the connection
 * stays up.
 */
final class Regression_f1_capture_link_port_zero_gossip {

  private static final long MAGIC = 2;

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void aPortZeroAddressIsSkippedAndTheValidOneKept() throws Exception {
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Thread peer =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try (Socket socket = listener.accept()) {
                      Mux mux =
                          new Mux(
                              new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
                      mux.start();
                      var handshake = mux.responderChannel(MiniProtocolId.HANDSHAKE);
                      int version = handshake.receive(Handshake::decodeOffers).lastKey();
                      VersionData ours =
                          new VersionData(MAGIC, false, Handshake.PEER_SHARING_ENABLED, false);
                      handshake.send(Handshake.acceptVersion(version, ours));
                      var sharing = mux.responderChannel(MiniProtocolId.PEER_SHARING);
                      sharing.receive(PeerSharing::decodeRequest);
                      sharing.send(
                          PeerSharing.sharePeers(
                              List.of(
                                  new PeerAddress.Ipv4(0x08080801L, 0),
                                  new PeerAddress.Ipv4(0x08080802L, 3002))));
                      try {
                        sharing.receive(PeerSharing::decodeRequest); // until the link drops us
                      } catch (RuntimeException closed) {
                        // expected once the link closes
                      }
                      mux.close();
                    } catch (Exception ignored) {
                      // the test thread asserts on the link side
                    }
                  });

      OutboundN2nCaptureTransport.Settings settings =
          new OutboundN2nCaptureTransport.Settings(
              MAGIC,
              Duration.ofSeconds(5),
              Duration.ofSeconds(5),
              Duration.ofSeconds(20),
              Duration.ofSeconds(5),
              32,
              2,
              true,
              List.of());
      PeerDeliveryObserver.Peer source =
          new PeerDeliveryObserver.Peer(new byte[] {127, 0, 0, 1}, listener.getLocalPort());
      try (OutboundN2nCaptureTransport transport = OutboundN2nCaptureTransport.open(settings)) {
        PeerSelectionRuntime.Connection connection = transport.connect(source).orElseThrow();
        List<PeerDeliveryObserver.Peer> got = connection.discover(2);
        assertEquals(1, got.size(), "the valid address survives the port-0 one");
        assertEquals(3002, got.get(0).port());
        assertTrue(connection.isAlive(), "a skipped address does not end the connection");
        connection.close();
      }
      peer.join();
    }
  }
}
