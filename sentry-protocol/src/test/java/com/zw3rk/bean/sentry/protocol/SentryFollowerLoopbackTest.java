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
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The S1 connect path end-to-end over an in-memory loopback: the {@link SentryFollower} dials a fake
 * peer (our HandshakeServer + KeepAliveServer), negotiates the handshake, and emits {@code
 * peer_handshake_complete}. No real socket — the connector returns the loopback client mux.
 */
final class SentryFollowerLoopbackTest {

  private Mux clientMux;
  private Mux serverMux;
  private final AtomicBoolean running = new AtomicBoolean(true);

  @AfterEach
  void tearDown() {
    running.set(false);
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  @Test
  @Timeout(20)
  void completesHandshakeAndEmitsPeerEvent() throws IOException, InterruptedException {
    long magic = Network.PREVIEW.magic();
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    // Fake peer: answer the handshake, then answer keep-alive probes.
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                HandshakeServer.respond(serverMux.responderChannel(MiniProtocolId.HANDSHAKE), magic);
              } catch (RuntimeException ignored) {
                // connection torn down at end of test
              }
            });
    Thread.ofVirtual()
        .start(new KeepAliveServer(serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);

    CollectingSentryEventSink sink = new CollectingSentryEventSink();
    SentryFollower follower =
        new SentryFollower(
            Network.PREVIEW, sink, new byte[] {1, 2, 3}, "key-1", peer -> clientMux, 200);

    Thread.ofVirtual()
        .start(() -> follower.follow(new PeerAddress("loopback", 3001), running::get));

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
  }
}
