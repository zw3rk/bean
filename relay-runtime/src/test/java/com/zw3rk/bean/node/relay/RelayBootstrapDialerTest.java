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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import java.net.InetAddress;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link RelayBootstrapDialer} (#89): the light relay dials public bootstrap relays and peers with
 * them (InitiatorAndResponder + PeerSharing) so its reachable address enters the gossip graph. This
 * covers the NEW behaviour — parsing the bootstrap spec and actually dialling + completing the
 * handshake against a peer. The served responder bundle ({@link N2nResponders}) and the {@code
 * PeerSharingServer} are exercised by their own suites (inbound + on the producer's outbound
 * serve); here we prove the dialer joins to a peer that accepts.
 */
final class RelayBootstrapDialerTest {

  private static final long MAGIC = 2L; // Preview

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  @Test
  void parsesHostPortSpecs() {
    List<RelayBootstrapDialer.Peer> peers =
        RelayBootstrapDialer.parse("a.example:3001|b.example:6000, c.example:3002");
    assertEquals(3, peers.size());
    assertEquals(new RelayBootstrapDialer.Peer("a.example", 3001), peers.get(0));
    assertEquals(new RelayBootstrapDialer.Peer("b.example", 6000), peers.get(1));
    assertEquals(new RelayBootstrapDialer.Peer("c.example", 3002), peers.get(2));
    assertTrue(RelayBootstrapDialer.parse(null).isEmpty(), "null spec ⇒ no peers");
    assertTrue(RelayBootstrapDialer.parse("   ").isEmpty(), "blank spec ⇒ no peers");
    assertThrows(RuntimeException.class, () -> RelayBootstrapDialer.parse("no-port-here"));
  }

  @Test
  @Timeout(30)
  void dialsAndPeersWithABootstrapRelay() throws Exception {
    // Stand-in bootstrap peer: a RelayServer that accepts inbound + does the responder handshake.
    // When our dialer connects (InitiatorAndResponder + PeerSharing=1), its onPeerConnected fires —
    // proving the dialer dialled out and completed the N2N handshake.
    WindowedChainReader peerWindow = new WindowedChainReader(100, 100);
    AtomicBoolean peerSawUsConnect = new AtomicBoolean(false);
    try (RelayServer bootstrapPeer =
        new RelayServer(
            0,
            MAGIC,
            peerWindow,
            null,
            (base, p) -> base,
            p -> peerSawUsConnect.set(true),
            p -> {})) {
      bootstrapPeer.start();

      WindowedChainReader ourWindow = new WindowedChainReader(100, 100); // what we would serve
      IntFunction<List<PeerAddress>> advertise =
          n -> List.of(PeerAddress.of(InetAddress.getLoopbackAddress(), 3002));
      AtomicBoolean running = new AtomicBoolean(true);
      RelayBootstrapDialer dialer =
          new RelayBootstrapDialer(
              List.of(new RelayBootstrapDialer.Peer("localhost", bootstrapPeer.port())),
              MAGIC,
              ourWindow,
              advertise,
              running::get);
      dialer.start();

      await(peerSawUsConnect::get, 15_000);
      assertTrue(peerSawUsConnect.get(), "the dialer dialled + handshaked with the bootstrap peer");

      running.set(false); // let the dial loop drain
    }
  }

  @Test
  void dialledPeersExposesTheDialableSetAsConnectablePeerAddresses() throws Exception {
    // #100: the accessor exposes the (bootstrap-seeded) dialled set as connectable PeerAddresses —
    // each host:LISTENING-port, the authoritative DIALABLE peers worth gossiping. Numeric IP
    // literals resolve with no DNS lookup.
    RelayBootstrapDialer dialer =
        new RelayBootstrapDialer(
            List.of(
                new RelayBootstrapDialer.Peer("5.6.7.8", 3001),
                new RelayBootstrapDialer.Peer("9.10.11.12", 6000)),
            MAGIC,
            new WindowedChainReader(100, 100),
            n -> List.of(),
            () -> true);
    List<PeerAddress> peers = dialer.dialledPeers();
    assertEquals(2, peers.size(), "both bootstrap peers exposed as dialable addresses");
    assertTrue(peers.contains(PeerAddress.of(InetAddress.getByName("5.6.7.8"), 3001)));
    assertTrue(peers.contains(PeerAddress.of(InetAddress.getByName("9.10.11.12"), 6000)));
  }

  @Test
  @Timeout(30)
  void dialledPeersSkipsAnUnresolvableHost() throws Exception {
    // A bootstrap host that never resolves (RFC 6761 reserves the .invalid TLD) must be skipped,
    // not throw — a PeerSharing responder must never fault; the numeric-IP peer is still shared.
    RelayBootstrapDialer dialer =
        new RelayBootstrapDialer(
            List.of(
                new RelayBootstrapDialer.Peer("5.6.7.8", 3001),
                new RelayBootstrapDialer.Peer("does-not-exist.invalid", 3001)),
            MAGIC,
            new WindowedChainReader(100, 100),
            n -> List.of(),
            () -> true);
    assertEquals(
        List.of(PeerAddress.of(InetAddress.getByName("5.6.7.8"), 3001)),
        dialer.dialledPeers(),
        "the unresolvable host is skipped; the resolvable numeric IP is kept");
  }

  @Test
  void selectsNewPeersDeDupedAndCapped() {
    // #97 consume side: the pure de-dup + cap policy behind dialling PeerSharing-discovered peers.
    RelayBootstrapDialer.Peer a =
        new RelayBootstrapDialer.Peer("10.0.0.1", 3001); // already dialled
    RelayBootstrapDialer.Peer b = new RelayBootstrapDialer.Peer("10.0.0.2", 3001);
    RelayBootstrapDialer.Peer c = new RelayBootstrapDialer.Peer("10.0.0.3", 3001);
    RelayBootstrapDialer.Peer d = new RelayBootstrapDialer.Peer("10.0.0.4", 3001);
    Set<RelayBootstrapDialer.Peer> dialled =
        new HashSet<>(List.of(a)); // one bootstrap peer already

    // Learned batch repeats an already-dialled peer (a) and a within-batch duplicate (b) — both
    // must
    // be dropped — and offers more NEW peers (b, c, d) than the cap has room for.
    List<RelayBootstrapDialer.Peer> learned = List.of(a, b, b, c, d);

    // Cap total dialled at 3: one slot is taken (a), so exactly two new peers fit → b then c; d is
    // dropped by the cap, the second b by within-batch de-dup, a by already-dialled de-dup.
    List<RelayBootstrapDialer.Peer> selected =
        RelayBootstrapDialer.selectNewPeers(learned, dialled, 3);
    assertEquals(List.of(b, c), selected, "de-dup vs already-dialled + within-batch, then cap");

    // The helper is pure: it must NOT mutate the caller's dialled set.
    assertEquals(Set.of(a), dialled, "selectNewPeers must not mutate the dialled set");

    // At (or above) the cap, nothing new is admitted.
    assertTrue(
        RelayBootstrapDialer.selectNewPeers(List.of(b, c), new HashSet<>(List.of(a, b, c)), 2)
            .isEmpty(),
        "already at the cap ⇒ no discovered peer added");
  }

  @Test
  @Timeout(30)
  void requestsPeersFromBootstrapAndDialsDiscoveredOnes() throws Exception {
    // A "discovered" peer we expect the dialer to reach ONLY by learning its address via
    // PeerSharing — a second RelayServer that flips a flag when someone connects + handshakes.
    WindowedChainReader discoveredWindow = new WindowedChainReader(100, 100);
    AtomicBoolean discoveredSawUsConnect = new AtomicBoolean(false);
    try (RelayServer discoveredPeer =
        new RelayServer(
            0,
            MAGIC,
            discoveredWindow,
            null,
            (base, p) -> base,
            p -> discoveredSawUsConnect.set(true),
            p -> {})) {
      discoveredPeer.start();

      // The bootstrap peer advertises PeerSharing=1 and, when queried, hands back exactly the
      // discovered peer's address (plus a self-duplicate to exercise de-dup on the wire path).
      WindowedChainReader bootWindow = new WindowedChainReader(100, 100);
      try (RelayServer bootstrapPeer = new RelayServer(0, MAGIC, bootWindow, null)) {
        List<PeerAddress> shared =
            List.of(
                PeerAddress.of(InetAddress.getLoopbackAddress(), discoveredPeer.port()),
                PeerAddress.of(InetAddress.getLoopbackAddress(), discoveredPeer.port()));
        bootstrapPeer.servePeerSharing(n -> shared);
        bootstrapPeer.start();

        WindowedChainReader ourWindow = new WindowedChainReader(100, 100);
        IntFunction<List<PeerAddress>> advertise =
            n -> List.of(PeerAddress.of(InetAddress.getLoopbackAddress(), 3002));
        AtomicBoolean running = new AtomicBoolean(true);
        // The discovered peer is an in-process loopback RelayServer, which the production dial
        // filter
        // (#156) correctly rejects as non-public — so this test injects a permissive accept-all
        // filter to exercise the PeerSharing discover→dial mechanism itself (the filter has its own
        // +/- coverage in Regression_156_relay_dial_filter / PublicPeerFilterTest).
        RelayBootstrapDialer dialer =
            new RelayBootstrapDialer(
                List.of(new RelayBootstrapDialer.Peer("localhost", bootstrapPeer.port())),
                MAGIC,
                ourWindow,
                advertise,
                running::get,
                RelayBootstrapDialer.DEFAULT_MAX_DIALLED_PEERS,
                addr -> true);
        dialer.start();

        await(discoveredSawUsConnect::get, 20_000);
        assertTrue(
            discoveredSawUsConnect.get(),
            "the dialer learned the peer over PeerSharing and dialled it");

        running.set(false); // let the dial loops drain
      }
    }
  }
}
