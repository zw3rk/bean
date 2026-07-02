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
import java.util.List;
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
}
