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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The S1 connect path end-to-end over a real localhost socket: the {@link SentryFollower} dials a
 * fake peer (our HandshakeServer + KeepAliveServer), negotiates the handshake declaring
 * InitiatorAndResponder, and emits {@code peer_handshake_complete}.
 */
final class SentryFollowerLoopbackTest {

  @Test
  @Timeout(20)
  void completesHandshakeAndEmitsPeerEvent() throws InterruptedException {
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
            })) {

      CollectingSentryEventSink sink = new CollectingSentryEventSink();
      AtomicBoolean running = new AtomicBoolean(true);
      SentryFollower follower =
          new SentryFollower(
              Network.PREVIEW,
              sink,
              new byte[] {1, 2, 3},
              "key-1",
              SentryConnector.tcp(5_000),
              CaptureState.create(1000, 1000),
              CaptureConfig.lightBody());
      Thread.ofVirtual().start(() -> follower.follow(peer.address(), running::get));

      try {
        Optional<SentryPayload> handshake = Optional.empty();
        for (int i = 0; i < 200 && handshake.isEmpty(); i++) {
          handshake = sink.firstOfKind("peer_handshake_complete");
          Thread.sleep(50);
        }
        assertTrue(handshake.isPresent(), "follower should emit peer_handshake_complete");
        SentryPayload.PeerEvent pe = (SentryPayload.PeerEvent) handshake.get();
        assertEquals("outbound", pe.direction());
        assertTrue(
            Integer.parseInt(pe.negotiatedVersion()) >= 7, "a real N2N version is negotiated");
      } finally {
        running.set(false);
      }
    }
  }
}
