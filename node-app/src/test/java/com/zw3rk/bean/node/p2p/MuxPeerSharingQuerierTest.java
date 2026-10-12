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
package com.zw3rk.bean.node.p2p;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.peerselection.PeerSharingDiscovery;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.relay.NodeAppLoopbackBind;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link MuxPeerSharingQuerier} against a real {@link RelayServer} over loopback TCP: it opens a
 * mux bearer, negotiates the N2N handshake requesting PeerSharing, runs the PeerSharing client and
 * returns the served addresses — and reports willingness from the peer's accepted handshake. Also
 * drives it through {@link PeerSharingDiscovery} so the full client wiring (#100) is exercised end
 * to end against a serving node (the regression: a node discovers + would dial peers learned via
 * PeerSharing).
 */
final class MuxPeerSharingQuerierTest {

  private static final long MAGIC = 42L; // a private devnet magic

  private RelayServer sharing; // advertises + serves PeerSharing
  private RelayServer notSharing; // does NOT advertise PeerSharing

  /** A served public address the sharing relay hands out (8.8.8.8:3001). */
  private static final PeerAddress SERVED = new PeerAddress.Ipv4(0x08080808L, 3001);

  /** An empty {@link ChainReader} — the relay needs one but the test only exercises PeerSharing. */
  private static ChainReader emptyReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0L);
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

  @AfterEach
  void tearDown() {
    if (sharing != null) {
      sharing.close();
    }
    if (notSharing != null) {
      notSharing.close();
    }
  }

  @Test
  @Timeout(20)
  void queriesAServingRelayOverRealTcp() throws IOException {
    sharing = NodeAppLoopbackBind.relay(MAGIC, emptyReader());
    sharing.servePeerSharing(n -> List.of(SERVED)); // advertise + serve one public peer
    sharing.start();

    PeerAddress relayAddr = new PeerAddress.Ipv4(0x7F000001L, sharing.port()); // 127.0.0.1:port
    MuxPeerSharingQuerier querier = new MuxPeerSharingQuerier(MAGIC, 5_000);

    assertTrue(querier.isWilling(relayAddr), "the relay advertised PeerSharingEnabled");
    List<PeerAddress> shared = querier.requestPeers(relayAddr, 8);
    assertEquals(List.of(SERVED), shared, "the served public peer is returned over the real wire");
  }

  @Test
  @Timeout(20)
  void reportsUnwillingForARelayThatDoesNotAdvertise() throws IOException {
    // no servePeerSharing → advertises off
    notSharing = NodeAppLoopbackBind.relay(MAGIC, emptyReader());
    notSharing.start();

    PeerAddress relayAddr = new PeerAddress.Ipv4(0x7F000001L, notSharing.port());
    MuxPeerSharingQuerier querier = new MuxPeerSharingQuerier(MAGIC, 5_000);

    assertFalse(
        querier.isWilling(relayAddr), "a relay that did not advertise PeerSharing is unwilling");
    assertTrue(
        querier.requestPeers(relayAddr, 8).isEmpty(),
        "we never ask (and so get nothing from) an unwilling peer");
  }

  @Test
  @Timeout(20)
  void unreachablePeerYieldsEmptyNotAnException() {
    // Nothing listening on this port — the querier must swallow the failure (best-effort
    // discovery).
    PeerAddress dead = new PeerAddress.Ipv4(0x7F000001L, 1); // 127.0.0.1:1 (privileged, closed)
    MuxPeerSharingQuerier querier = new MuxPeerSharingQuerier(MAGIC, 500);

    assertFalse(querier.isWilling(dead), "an unreachable peer is treated as unwilling");
    assertTrue(querier.requestPeers(dead, 8).isEmpty(), "an unreachable peer yields no peers");
  }

  @Test
  @Timeout(25)
  void discoveryGrowsItsPoolFromAServingRelay() throws IOException {
    sharing = NodeAppLoopbackBind.relay(MAGIC, emptyReader());
    sharing.servePeerSharing(n -> List.of(SERVED));
    sharing.start();

    PeerAddress relayAddr = new PeerAddress.Ipv4(0x7F000001L, sharing.port());
    MuxPeerSharingQuerier querier = new MuxPeerSharingQuerier(MAGIC, 5_000);
    PeerSharingDiscovery discovery =
        PeerSharingDiscovery.builder(querier)
            .established(() -> Set.of(relayAddr)) // we are "connected" to the relay
            .known(Set::of)
            .self(Set.of())
            .maxPool(64)
            .build();

    discovery.discoverOnce(8);

    assertTrue(
        discovery.discovered().contains(SERVED),
        "discovery grew its dialable pool with the relay's shared peer over real TCP");
  }
}
