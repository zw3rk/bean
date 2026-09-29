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
package com.zw3rk.bean.network.protocols.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Acceptance test for the #96 {@code expectProxyHeader} accept path: on a load-balanced fan-out the
 * {@link RelayServer} must recover a forwarded peer's <b>real client IP</b> from the PROXY protocol
 * header and use it as the peer label handed to the connect callback (the identity the #89
 * external-vs-sibling gauge keys on), while an <em>un-proxied</em> direct connection (no header — a
 * private-network sibling / loopback tunnel peer on the same listener) still works and keeps its
 * socket address. A present-but-malformed header is rejected before the handshake.
 */
final class RelayServerProxyProtocolTest {

  private static final long MAGIC = 2L; // Preview

  @Test
  void muxInboundLabelUsesTheProxiedPeerNotTheSocketAddress() {
    assertEquals(
        "in /203.0.113.7:51000", RelayServer.muxInboundLabel("inbound:/203.0.113.7:51000"));
    assertEquals("in /127.0.0.1:9", RelayServer.muxInboundLabel("inbound:/127.0.0.1:9"));
  }

  private static ChainReader emptyReader() {
    return new ChainReader() {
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
    };
  }

  private static void await(BooleanSupplier condition, long timeoutMillis) throws Exception {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        return; // caller asserts on the captured state
      }
      Thread.sleep(20);
    }
  }

  /** A RelayServer with expectProxyHeader on, capturing the connect-callback peer label. */
  private static RelayServer proxiedRelay(AtomicReference<String> captured) throws Exception {
    return new RelayServer(
        0,
        MAGIC,
        emptyReader(),
        null,
        (base, peer) -> base,
        captured::set, // onPeerConnected: capture the peer label
        peer -> {},
        RelayServer.MAX_CONNECTIONS,
        true, // forwardedInbound: external peers collapse to the one proxy source IP
        true); // expectProxyHeader: read the PROXY header at accept
  }

  /** Do the mux handshake over an already-connected socket (after any PROXY header was written). */
  private static HandshakeResult handshake(Socket socket) throws Exception {
    Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
    mux.start();
    return HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
  }

  @Test
  @Timeout(20)
  void aProxiedConnectionSurfacesTheRealClientIpAsThePeerLabel() throws Exception {
    AtomicReference<String> captured = new AtomicReference<>();
    try (RelayServer relay = proxiedRelay(captured)) {
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", relay.port()), 5_000);
        socket.setTcpNoDelay(true);
        // The load balancer prepends this before the mux bytes; the client is loopback but the
        // header advertises the real external pool IP.
        OutputStream out = socket.getOutputStream();
        out.write(
            "PROXY TCP4 203.0.113.7 10.0.0.1 51000 3001\r\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();

        assertInstanceOf(HandshakeResult.Accepted.class, handshake(socket));
        await(() -> captured.get() != null, 10_000);

        assertTrue(
            captured.get() != null && captured.get().contains("203.0.113.7"),
            "the peer label carries the REAL client IP, not the loopback proxy source: "
                + captured.get());
        assertTrue(
            relay.muxPeerLabels().stream().anyMatch(l -> l.contains("203.0.113.7")),
            "mux.peerLabel uses the proxied source, not 127.0.0.1: " + relay.muxPeerLabels());
      }
    }
  }

  @Test
  @Timeout(20)
  void anUnproxiedDirectConnectionStillWorksAndKeepsItsSocketAddress() throws Exception {
    // A private-network sibling / loopback peer reaches the SAME proxied listener with NO header. It
    // must NOT be rejected (that would break the sibling mesh + zero the internal gauge) — the
    // absent header
    // falls back to the socket address, exactly as an un-proxied listener behaves.
    // The listener peeks 12 bytes for a PROXY header before any mux byte. That read sits under
    // handshakeTimeoutMillis (SO_TIMEOUT, default 10 s) and handshakeDeadlineMillis (default 30 s).
    // Under suite load the test thread can be stalled longer than 10 s between connect() and the
    // first mux write. The peek then times out, the server closes the socket, and handshake()
    // throws MuxException (red: logs/ws36-proxy-red.log — a 1 ms budget closes the socket at the
    // deadline, "mux egress scheduler closed"). This test's @Timeout(20) is the hang bound. A
    // window longer than that keeps a scheduler stall from being a false reject. A real close
    // still fails the Accepted assertion.
    AtomicReference<String> captured = new AtomicReference<>();
    try (RelayServer relay = proxiedRelay(captured)) {
      relay.handshakeTimeoutMillis(60_000);
      relay.handshakeDeadlineMillis(60_000);
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", relay.port()), 5_000);
        socket.setTcpNoDelay(true);
        // No PROXY header — straight into the mux handshake.
        assertInstanceOf(HandshakeResult.Accepted.class, handshake(socket));
        await(() -> captured.get() != null, 10_000);

        assertTrue(captured.get() != null, "an un-proxied peer still connects");
        assertTrue(
            captured.get().contains("127.0.0.1") || captured.get().contains("localhost"),
            "with no header the label keeps the loopback socket address: " + captured.get());
        assertTrue(
            relay.muxPeerLabels().stream()
                .anyMatch(l -> l.contains("127.0.0.1") || l.contains("localhost")),
            "Absent PROXY keeps the socket address on the mux label: " + relay.muxPeerLabels());
      }
    }
  }

  @Test
  @Timeout(20)
  void aMalformedProxyHeaderIsRejectedBeforeTheHandshake() throws Exception {
    AtomicReference<String> captured = new AtomicReference<>();
    try (RelayServer relay = proxiedRelay(captured)) {
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", relay.port()), 5_000);
        socket.setTcpNoDelay(true);
        // A PROXY signature with a broken body (bad octet) — the relay must reject the connection.
        OutputStream out = socket.getOutputStream();
        out.write("PROXY TCP4 1.2.3.999 5.6.7.8 9 10\r\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();

        HandshakeResult result;
        try {
          result = handshake(socket); // the server dropped the socket ⇒ handshake cannot complete
        } catch (RuntimeException expected) {
          result = null; // a mux/IO failure is the expected symptom of the rejection
        }
        await(() -> captured.get() != null, 1_500);

        assertNull(captured.get(), "a malformed PROXY header must not register a peer");
        assertFalse(
            result instanceof HandshakeResult.Accepted,
            "a rejected connection never completes the handshake");
      }
    }
  }
}
