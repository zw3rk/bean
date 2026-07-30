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
package com.zw3rk.bean.sentry.protocol;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingServer;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** PeerSharing discovery stays owner-visible through the retained provider-backed outbound. */
final class PeerSelectionOutboundPeerDiscoveryTest {

  @Test
  @Timeout(30)
  void discoversPeersViaProviderBackedPeerSharing() throws Exception {
    long magic = Network.PREVIEW.magic();
    List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> shared =
        List.of(
            new com.zw3rk.bean.network.protocols.peersharing.PeerAddress.Ipv4(
                0x08080808L, 3001),
            new com.zw3rk.bean.network.protocols.peersharing.PeerAddress.Ipv4(
                0x01010101L, 3001));
    ChainReader originChain = new OriginChainReader();

    try (LoopbackServer peer =
            LoopbackServer.start(
                serverMux -> {
                  Thread.ofVirtual()
                      .start(
                          () -> {
                            try {
                              HandshakeServer.respond(
                                  serverMux.responderChannel(MiniProtocolId.HANDSHAKE),
                                  magic,
                                  Handshake.PEER_SHARING_ENABLED);
                            } catch (RuntimeException ignored) {
                              // torn down at end of test
                            }
                          });
                  Thread.ofVirtual()
                      .start(
                          new KeepAliveServer(serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE))
                              ::run);
                  Thread.ofVirtual()
                      .start(
                          new ChainSyncServer(
                                  serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC),
                                  originChain)
                              ::run);
                  Thread.ofVirtual()
                      .start(
                          new BlockFetchServer(
                                  serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH),
                                  originChain)
                              ::run);
                  Thread.ofVirtual()
                      .start(
                          new PeerSharingServer(
                                  serverMux.responderChannel(MiniProtocolId.PEER_SHARING),
                                  amount -> shared)
                              ::run);
                });
        PeerSelectionOutbound outbound =
            new PeerSelectionOutbound(
                Network.PREVIEW,
                List.of(peer.address()),
                /* targetPeers= */ 1,
                1_000,
                60_000,
                /* peerSharing= */ true,
                new byte[] {1, 2, 3},
                "k",
                new CollectingSentryEventSink(),
                CaptureState.create(100, 100),
                CaptureConfig.lightBody(),
                /* knownSet= */ null,
                /* bodyCoordinator= */ null,
                List.of())) {
      outbound.start();
      awaitTrue(
          Duration.ofSeconds(15),
          () -> outbound.knownPeers() >= 3,
          "provider-backed discovery must add both shared public peers to the seed");
    }
  }

  private static void awaitTrue(Duration timeout, BooleanSupplier condition, String message)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(25);
    }
    assertTrue(condition.getAsBoolean(), message);
  }

  /** A reader that intersects origin and serves no headers. */
  private static final class OriginChainReader implements ChainReader {
    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return points.stream().filter(Point::isOrigin).findFirst();
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.empty();
    }
  }
}
