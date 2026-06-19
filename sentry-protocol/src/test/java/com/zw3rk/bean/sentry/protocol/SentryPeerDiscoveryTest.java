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
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * P2P peer discovery end-to-end over a real socket: the follower negotiates PeerSharing, the fake
 * peer shares two addresses, and the follower converts and reports them to its {@link PeerSink}.
 * This is how a sentry finds its sentry-peers from the network rather than a static list (§6.1).
 */
final class SentryPeerDiscoveryTest {

  @Test
  @Timeout(30)
  void discoversPeersViaPeerSharing() throws InterruptedException {
    long magic = Network.PREVIEW.magic();
    List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> shared =
        List.of(
            new com.zw3rk.bean.network.protocols.peersharing.PeerAddress.Ipv4(
                0x0a000001L, 3001), // 10.0.0.1:3001
            new com.zw3rk.bean.network.protocols.peersharing.PeerAddress.Ipv4(
                0x0a000002L, 3001)); // 10.0.0.2:3001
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
                              serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC), originChain)
                          ::run);
              Thread.ofVirtual()
                  .start(
                      new BlockFetchServer(
                              serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH), originChain)
                          ::run);
              Thread.ofVirtual()
                  .start(
                      new PeerSharingServer(
                              serverMux.responderChannel(MiniProtocolId.PEER_SHARING),
                              amount -> shared)
                          ::run);
            })) {

      List<PeerAddress> discovered = new CopyOnWriteArrayList<>();
      PeerSink sink = discovered::addAll;
      AtomicBoolean running = new AtomicBoolean(true);
      SentryFollower follower =
          new SentryFollower(
              Network.PREVIEW,
              new CollectingSentryEventSink(),
              new byte[] {1, 2, 3},
              "k",
              SentryConnector.tcp(5_000),
              CaptureState.create(100, 100),
              CaptureConfig.lightBody(),
              sink);
      Thread.ofVirtual().start(() -> follower.follow(peer.address(), running::get));

      try {
        boolean got = false;
        for (int i = 0; i < 300 && !got; i++) {
          got = discovered.size() >= 2;
          Thread.sleep(50);
        }
        assertTrue(got, "the follower should discover peers via PeerSharing");
        assertTrue(discovered.contains(new PeerAddress("10.0.0.1", 3001)), "converted to host:port");
        assertTrue(discovered.contains(new PeerAddress("10.0.0.2", 3001)));
      } finally {
        running.set(false);
      }
    }
  }

  /** A reader that intersects origin and serves no headers — keeps the follow loop blocked, not failing. */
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
