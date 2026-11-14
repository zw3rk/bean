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
package com.zw3rk.bean.network.protocols.peersharing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The PeerSharing responder answers a peer's share-requests with addresses from a supplied pool,
 * over the real mux. Drives our {@link PeerSharingServer} with the real {@link PeerSharingClient}
 * across piped bearers — a full encode→mux→decode→reply→decode round-trip on mini-protocol 10.
 */
final class PeerSharingServerTest {

  private static final PeerAddress V4 = new PeerAddress.Ipv4(0x01020304L, 3001);
  private static final PeerAddress V6 = new PeerAddress.Ipv6(1L, 2L, 3L, 4L, 3002);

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

  @Test
  @Timeout(15)
  void responderSharesUpToRequestedPeers() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    // A fixed pool of two peers; the server truncates to the requested amount. HC15: which peers
    // and in what order is PeerShareSelection's salted choice, not the pool's order.
    Thread.ofVirtual()
        .start(
            new PeerSharingServer(
                    serverMux.responderChannel(MiniProtocolId.PEER_SHARING),
                    amount -> List.of(V4, V6))
                ::run);

    PeerSharingClient client =
        new PeerSharingClient(clientMux.channel(MiniProtocolId.PEER_SHARING));
    assertEquals(
        Set.of(V4, V6),
        Set.copyOf(client.requestPeers(5)),
        "asks for 5, pool has 2 → both shared");
    List<PeerAddress> one = client.requestPeers(1);
    assertEquals(1, one.size(), "asks for 1 → truncated to one");
    assertTrue(Set.of(V4, V6).containsAll(one), "… taken from the pool");
    client.done();
  }

  @Test
  @Timeout(15)
  void clientRejectsAnOverAmountReplyAsAProtocolViolation() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    // A malicious responder that replies with 4 peers regardless of the requested amount (bypassing
    // the well-behaved PeerSharingServer, which truncates). N-PS (owner decision 2026-09-26: match
    // upstream): as in ouroboros-network's peerSharingClient, this is a
    // PeerSharingProtocolViolation, not a reply to cap.
    PeerAddress p1 = new PeerAddress.Ipv4(0x01010101L, 1);
    PeerAddress p2 = new PeerAddress.Ipv4(0x02020202L, 2);
    PeerAddress p3 = new PeerAddress.Ipv4(0x03030303L, 3);
    PeerAddress p4 = new PeerAddress.Ipv4(0x04040404L, 4);
    var responder = serverMux.responderChannel(MiniProtocolId.PEER_SHARING);
    Thread.ofVirtual()
        .start(
            () -> {
              responder.receive(PeerSharing::decodeRequest); // consume the MsgShareRequest
              responder.send(PeerSharing.sharePeers(List.of(p1, p2, p3, p4)));
            });

    PeerSharingClient client =
        new PeerSharingClient(clientMux.channel(MiniProtocolId.PEER_SHARING));
    PeerSharingProtocolViolation violation =
        assertThrows(PeerSharingProtocolViolation.class, () -> client.requestPeers(2));
    assertEquals(2, violation.requested());
    assertEquals(4, violation.received());
  }
}
