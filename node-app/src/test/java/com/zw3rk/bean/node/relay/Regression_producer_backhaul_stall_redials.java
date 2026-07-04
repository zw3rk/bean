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
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (#92): a <b>silently black-holed relay backhaul</b> must make the PRODUCER ({@link
 * RelayUpstreamClient}) tear the connection down and <em>re-dial</em> within a few seconds — not
 * park serving on the dead link for the ~135 s read backstop.
 *
 * <p>This is the producer-side twin of {@link Regression_relay_backhaul_stall_frees_follow}.
 * Topology-(i): the NAT'd producer dials the relay and serves its chain back; the relay
 * authenticates it, then follows. In production the fly edge proxy sometimes app-level black-holes
 * the connection — it still ACKs at TCP, so OS keepalive can't see it (mode B) — and the relay
 * stops driving the follow. Before the fix the producer only ran the KeepAlive <em>responder</em>
 * (it answered the relay's probes) and had no way to notice the relay went quiet, so it stayed
 * parked on the dead link until the 135 s read timeout finally fired.
 *
 * <p>The fake relay here handshakes + runs the {@link RelayAuth} challenge (a valid cert — so the
 * producer authenticates and enters the steady-state serve), then goes <b>wholly silent</b>: it
 * neither probes the producer nor answers the producer's own KeepAlive probes (it runs no {@link
 * com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer}). With the producer-side
 * KeepAlive prober the producer must detect the stall in ~1–2 s, close the mux, and re-dial — the
 * fake relay's accept loop sees a SECOND connection well inside this test's budget. Without the fix
 * the second dial only comes at ~135 s, so the bounded await fails (RED).
 */
final class Regression_producer_backhaul_stall_redials {

  private static final long MAGIC = 2L; // Preview
  private static final long EXPIRES = 4_102_444_800L;

  private static byte[] seed(int b) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    java.util.Arrays.fill(s, (byte) b);
    return s;
  }

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  /** A trivial chain the producer "serves"; the silent relay never drives it, so it stays idle. */
  private static final class IdleReader implements ChainReader {
    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return Optional.of(Point.ORIGIN);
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

  /**
   * A bare {@link ServerSocket} "relay": accept, complete the handshake + {@link RelayAuth}
   * challenge, then go silent (no KeepAliveServer, no probing). Counts every accepted connection so
   * the test can assert the producer re-dialed.
   */
  private static final class SilentRelay implements AutoCloseable {
    private final ServerSocket serverSocket;
    private final byte[] coldVKey;
    private final AtomicInteger accepts = new AtomicInteger();
    private final AtomicBoolean running = new AtomicBoolean(true);

    SilentRelay(byte[] coldVKey) throws Exception {
      this.serverSocket = new ServerSocket(0);
      this.coldVKey = coldVKey.clone();
      Thread.ofVirtual().name("silent-relay-accept").start(this::acceptLoop);
    }

    int port() {
      return serverSocket.getLocalPort();
    }

    int accepts() {
      return accepts.get();
    }

    private void acceptLoop() {
      while (running.get()) {
        try {
          Socket socket = serverSocket.accept();
          Thread.ofVirtual().name("silent-relay-serve").start(() -> handleThenGoSilent(socket));
        } catch (Exception closed) {
          return;
        }
      }
    }

    private void handleThenGoSilent(Socket socket) {
      try {
        socket.setTcpNoDelay(true);
        Mux mux =
            new Mux(
                new StreamBearer(socket.getInputStream(), socket.getOutputStream()),
                Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
                RelayUpstreamListener.UPSTREAM_PROTOCOLS);
        mux.start();
        HandshakeResult hs =
            HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC);
        if (!(hs instanceof HandshakeResult.Accepted)) {
          return;
        }
        // We are the auth initiator (the relay challenges the dialer), like RelayUpstreamListener.
        if (!RelayAuth.challengeAndVerify(
            mux.channel(MiniProtocolId.RELAY_UPSTREAM_AUTH), coldVKey, MAGIC)) {
          return;
        }
        // Authenticated. Count it — this is the "producer connected" event the test watches — then
        // go WHOLLY silent: never probe, never answer the producer's probes. The mode-B black hole.
        accepts.incrementAndGet();
        // Park until the producer tears the connection down (or the test ends); serve nothing.
        while (running.get() && !mux.isClosed()) {
          Thread.sleep(50);
        }
      } catch (Exception ended) {
        // producer dropped us / we were closed — the accept loop handles the re-dial
      } finally {
        try {
          socket.close();
        } catch (Exception ignored) {
          // best-effort
        }
      }
    }

    @Override
    public void close() {
      running.set(false);
      try {
        serverSocket.close();
      } catch (Exception ignored) {
        // best-effort
      }
    }
  }

  @Test
  @Timeout(60)
  void aSilentlyBlackHoledRelayMakesTheProducerReDial() throws Exception {
    byte[] coldSecret = seed(0x33);
    byte[] coldVKey = Ed25519.derivePublicKey(coldSecret);
    RelayAuthKeygen.Credential cred = RelayAuthKeygen.mint(coldSecret, MAGIC, 0, EXPIRES);

    AtomicBoolean running = new AtomicBoolean(true);
    Thread producer = null;
    try (SilentRelay relay = new SilentRelay(coldVKey)) {
      producer =
          Thread.ofVirtual()
              .name("test-producer-92")
              .start(
                  () ->
                      RelayUpstreamClient.serve(
                          "localhost",
                          relay.port(),
                          MAGIC,
                          cred.authSecret(),
                          cred.cert(),
                          new IdleReader(),
                          null,
                          running::get,
                          250)); // short reconnect backoff so the re-dial is prompt

      // First dial: the producer connected + authenticated (the relay counted it).
      await(() -> relay.accepts() >= 1, 15_000);
      // The stall must be detected + re-dialed FAST — well inside the 135 s read backstop. Without
      // the producer-side KeepAlive prober the second dial only comes at ~135 s, so this fails
      // (RED).
      await(() -> relay.accepts() >= 2, 20_000);
      assertTrue(relay.accepts() >= 2, "the producer re-dialed after the backhaul went silent");
    } finally {
      running.set(false);
      if (producer != null) {
        producer.interrupt();
        producer.join(2_000);
      }
    }
  }
}
