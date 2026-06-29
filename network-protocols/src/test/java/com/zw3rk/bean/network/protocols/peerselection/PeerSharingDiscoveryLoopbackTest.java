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
package com.zw3rk.bean.network.protocols.peerselection;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingClient;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingServer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End-to-end discovery over the <b>real PeerSharing mini-protocol on the real mux</b>: one bean
 * serves PeerSharing (its {@link PeerSharingServer}), and another bean's {@link
 * PeerSharingDiscovery} — over a mux-backed {@link PeerSharingDiscovery.PeerSharingQuerier} built
 * on the real {@link PeerSharingClient} — discovers the served addresses and grows its dialed pool
 * with them. The encode→mux→decode→reply→decode round-trip on mini-protocol 10 is exercised exactly
 * as it would be against a remote node (the regression for #100's wiring: discovered addresses
 * actually become dialable).
 */
final class PeerSharingDiscoveryLoopbackTest {

  private static final PeerAddress SERVED_1 = new PeerAddress.Ipv4(0x08080808L, 3001); // 8.8.8.8
  private static final PeerAddress SERVED_2 = new PeerAddress.Ipv4(0x01010101L, 3001); // 1.1.1.1
  private static final PeerAddress ASKER = new PeerAddress.Ipv4(0x0A000001L, 3001); // 10.0.0.1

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
  @Timeout(20)
  void discoversServedPeersOverTheRealMiniProtocol() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    // The serving bean answers share-requests with two routable public peers.
    Thread.ofVirtual()
        .start(
            new PeerSharingServer(
                    serverMux.responderChannel(MiniProtocolId.PEER_SHARING),
                    amount -> List.of(SERVED_1, SERVED_2))
                ::run);

    // The discovering bean's querier: a single established connection (ASKER) whose PeerSharing
    // channel is the real client over this mux. Willing (it negotiated PeerSharing).
    Map<PeerAddress, PeerSharingClient> clients = new ConcurrentHashMap<>();
    clients.put(ASKER, new PeerSharingClient(clientMux.channel(MiniProtocolId.PEER_SHARING)));
    PeerSharingDiscovery.PeerSharingQuerier querier =
        new PeerSharingDiscovery.PeerSharingQuerier() {
          @Override
          public List<PeerAddress> requestPeers(PeerAddress from, int amount) {
            PeerSharingClient c = clients.get(from);
            return c == null ? List.of() : c.requestPeers(amount);
          }

          @Override
          public boolean isWilling(PeerAddress peer) {
            return clients.containsKey(peer);
          }
        };

    PeerSharingDiscovery discovery =
        PeerSharingDiscovery.builder(querier)
            .established(() -> Set.of(ASKER))
            .known(Set::of)
            .self(Set.of())
            .maxPool(64)
            .build();

    discovery.discoverOnce(8);

    assertTrue(
        discovery.discovered().containsAll(Set.of(SERVED_1, SERVED_2)),
        "the discovering governor's pool grew with the addresses served over PeerSharing");
  }

  @Test
  @Timeout(20)
  void emptyShareResponseIsHandledGracefully() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    // The serving bean replies with an empty pool — a conformant, common response (it knows
    // nobody).
    Thread.ofVirtual()
        .start(
            new PeerSharingServer(
                    serverMux.responderChannel(MiniProtocolId.PEER_SHARING), amount -> List.of())
                ::run);

    Map<PeerAddress, PeerSharingClient> clients = new ConcurrentHashMap<>();
    clients.put(ASKER, new PeerSharingClient(clientMux.channel(MiniProtocolId.PEER_SHARING)));
    PeerSharingDiscovery.PeerSharingQuerier querier =
        new PeerSharingDiscovery.PeerSharingQuerier() {
          @Override
          public List<PeerAddress> requestPeers(PeerAddress from, int amount) {
            PeerSharingClient c = clients.get(from);
            return c == null ? List.of() : c.requestPeers(amount);
          }

          @Override
          public boolean isWilling(PeerAddress peer) {
            return clients.containsKey(peer);
          }
        };

    PeerSharingDiscovery discovery =
        PeerSharingDiscovery.builder(querier)
            .established(() -> Set.of(ASKER))
            .known(Set::of)
            .self(Set.of())
            .maxPool(64)
            .build();

    discovery.discoverOnce(8);

    assertTrue(discovery.discovered().isEmpty(), "an empty share response leaves the pool empty");
  }
}
