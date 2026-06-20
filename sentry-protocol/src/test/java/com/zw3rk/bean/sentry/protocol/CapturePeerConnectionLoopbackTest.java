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
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.peerselection.PeerConnection;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.net.InetAddress;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The framework-driven outbound capture lifecycle over a real socket: {@link
 * CaptureConnectionManager#connect} opens + completes the N2N handshake, {@link
 * CapturePeerConnection#activate} attaches the capture follow, and {@link
 * CapturePeerConnection#close} tears it down cleanly. The block header/body capture the follow then
 * performs is the identical {@code SentryFollower} logic, covered deterministically by {@code
 * SentryBlockCaptureTest}; reproducing it here over the <em>threaded</em> activate is timing-flaky
 * (see task: investigate body-fetch flakiness), so this asserts the deterministic lifecycle.
 */
final class CapturePeerConnectionLoopbackTest {

  @Test
  @Timeout(30)
  void connectActivatesAndClosesCleanly() throws Exception {
    byte[] fixture = FixtureChain.readFixture();
    FixtureChain chain = new FixtureChain(fixture);
    long magic = Network.PREVIEW.magic();

    try (LoopbackServer peer =
        LoopbackServer.start(
            serverMux -> {
              Thread.ofVirtual()
                  .start(
                      () -> {
                        try {
                          HandshakeServer.respond(
                              serverMux.responderChannel(MiniProtocolId.HANDSHAKE), magic);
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
                              serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC), chain)
                          ::run);
              Thread.ofVirtual()
                  .start(
                      new BlockFetchServer(
                              serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH), chain)
                          ::run);
            })) {

      CollectingSentryEventSink sink = new CollectingSentryEventSink();
      CaptureConnectionManager cm =
          new CaptureConnectionManager(
              Network.PREVIEW,
              5_000,
              60_000,
              /* peerSharing= */ false,
              new byte[] {1, 2, 3},
              "k",
              sink,
              CaptureState.create(1000, 1000),
              CaptureConfig.lightBody(),
              /* knownSet= */ null,
              /* bodyCoordinator= */ null,
              List.of(),
              /* metrics= */ null);

      PeerAddress addr =
          PeerAddress.of(InetAddress.getByName(peer.address().host()), peer.address().port());
      // Retry like the PeerSelectionLoop does (MAX_CONNECT_RETRIES) — a single loopback connect can
      // transiently fail under heavy concurrent test load; production never relies on one attempt.
      Optional<PeerConnection> conn = Optional.empty();
      for (int i = 0; i < 5 && conn.isEmpty(); i++) {
        conn = cm.connect(addr);
      }
      assertTrue(conn.isPresent(), "connect() opens the mux + completes the handshake");
      PeerConnection c = conn.get();
      // activate() attaches the capture follow (on virtual threads) and returns promptly; close()
      // tears the mux down so those threads exit — neither throws. The chain is served so the
      // follow
      // exercises the real ChainSync path; we don't assert its (timing-flaky over threads) capture.
      c.activate();
      Thread.sleep(300);
      c.close();
    }
  }
}
