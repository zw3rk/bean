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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD229: a relay that refuses the producer's handshake (wrong network magic) used to leave no log
 * line at all while the serve loop redialed forever. The refusal is now a named WARNING.
 */
final class Regression_zd229_refused_handshake_is_logged {

  private static final long MAGIC = 164L;
  private static final long EXPIRES = 4_102_444_800L;

  private static byte[] seed(int b) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    Arrays.fill(s, (byte) b);
    return s;
  }

  private static final class EmptyChainReader implements ChainReader {
    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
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
  }

  /** (-) A relay of another network refuses the handshake; the producer says so. */
  @Test
  @Timeout(30)
  void aRefusedHandshakeIsLogged() throws Exception {
    byte[] authSecret = seed(0x22);
    RelayAuthCert cert =
        RelayAuthCert.issue(seed(0x11), Ed25519.derivePublicKey(authSecret), 0, MAGIC, EXPIRES);
    AtomicBoolean running = new AtomicBoolean(true);
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream saved = System.err;
    Thread producer = null;
    try (ServerSocket relayListener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      System.setErr(new PrintStream(err, true));
      RelayEgressStatus status = new RelayEgressStatus("localhost", relayListener.getLocalPort(), 0);
      RelayUpstreamClient.ServeSpec spec =
          new RelayUpstreamClient.ServeSpec(
              "localhost",
              relayListener.getLocalPort(),
              MAGIC,
              authSecret,
              cert,
              new EmptyChainReader(),
              null,
              running::get,
              50,
              com.zw3rk.bean.node.DiffusionObserver.NOOP,
              status,
              null,
              null);
      producer = Thread.ofVirtual().start(() -> RelayUpstreamClient.serve(spec));
      try (Socket socket = relayListener.accept()) {
        Mux relay =
            new Mux(
                new StreamBearer(socket.getInputStream(), socket.getOutputStream()),
                Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
                Set.of(MiniProtocolId.HANDSHAKE.number()));
        relay.start();
        // The relay is on a different network: it refuses the proposal.
        HandshakeServer.respond(relay.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC + 1);
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!err.toString(StandardCharsets.UTF_8).contains("handshake refused")
            && System.nanoTime() < deadline) {
          Thread.sleep(25);
        }
        relay.close();
      }
    } finally {
      running.set(false);
      System.setErr(saved);
      if (producer != null) {
        producer.interrupt();
        producer.join(5_000);
      }
    }
    String log = err.toString(StandardCharsets.UTF_8);
    assertTrue(log.contains("handshake refused"), "expected a refusal line, got: " + log);
  }
}
