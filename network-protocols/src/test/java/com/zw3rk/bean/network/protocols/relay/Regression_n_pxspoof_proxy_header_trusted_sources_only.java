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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (N-PXSPOOF, adversarial review 2026-09-21) — <b>with {@code --expect-proxy-header} on,
 * the PROXY header was parsed on EVERY inbound socket, so any direct peer could forge its own
 * label</b>.
 *
 * <p>The label is not cosmetic: it keys the {@code ConsumerRegistry} ({@code putIfAbsent}/{@code
 * remove}, so a collision evicts a legitimate peer's entry) and every piece of telemetry
 * attribution. A peer that names another peer's endpoint takes over its registry slot.
 *
 * <p>The fix is the {@code set_real_ip_from} rule every reverse proxy has: a PROXY header is only
 * believed from a <b>trusted forwarder</b>. The default trusted set is loopback plus the private /
 * link-local ranges — which is exactly where a balancer fronting this node sits, per the #96
 * rationale that a proxied external peer "arrives from the balancer's private-network address" — and
 * an operator whose forwarder is public names it explicitly.
 *
 * <p>The three cases below share one wire script. (a) proves the mechanism is live: from a trusted
 * source the very same bytes DO relabel the connection. (b) is the finding: from an untrusted
 * source they do not. (c) proves (b) is a trust decision and not a broken listener: an untrusted
 * source that sends no header handshakes normally and is labelled by its socket address.
 */
final class Regression_n_pxspoof_proxy_header_trusted_sources_only {

  private static final long MAGIC = 42L;

  /** The endpoint a hostile peer claims to be — a public address it does not own. */
  private static final String FORGED_HOST = "203.0.113.7";

  private static final String PROXY_LINE =
      "PROXY TCP4 " + FORGED_HOST + " 198.51.100.1 4567 3001\r\n";

  /** A dormant chain reader: these tests never sync, only handshake. */
  private enum StubReader implements ChainReader {
    INSTANCE;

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

  private RelayServer proxyRelay(List<String> labels) throws IOException {
    return new RelayServer(
        0,
        MAGIC,
        StubReader.INSTANCE,
        null,
        (base, peer) -> base,
        labels::add,
        ignored -> {},
        RelayServer.MAX_CONNECTIONS,
        false,
        true); // expectProxyHeader
  }

  /**
   * Connect, optionally prepend the PROXY line, then handshake. Returns whether it was accepted.
   *
   * <p>After the handshake the connection is HELD OPEN until the relay has reported a peer label (or
   * {@code holdMillis} elapse). The relay reports the label only once it has finished setting up the
   * accepted connection; a client that closes the instant it sees MsgAcceptVersion races that setup
   * on a loaded host (the mux closes the socket on EOF first, the relay logs "Socket is closed" and
   * never reports the peer), which is a property of the test's early close, not of the label logic.
   */
  private static boolean connectAndHandshake(
      int port, boolean sendProxyLine, List<String> labels, long holdMillis) {
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
      if (sendProxyLine) {
        socket.getOutputStream().write(PROXY_LINE.getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
      }
      Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
      mux.start();
      try {
        boolean accepted =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC)
                instanceof HandshakeResult.Accepted;
        if (accepted) {
          awaitLabel(labels, holdMillis);
        }
        return accepted;
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return false;
      } finally {
        mux.close();
      }
    } catch (IOException | RuntimeException refused) {
      return false; // the relay dropped us — which is itself an outcome these tests assert on
    }
  }

  private static void awaitLabel(List<String> labels, long millis) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
    while (labels.isEmpty() && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
  }

  /**
   * <b>+</b> From a TRUSTED source (loopback is trusted by default) the PROXY header is still
   * honoured — #96 is preserved, and this is what makes the negative below non-vacuous: the exact
   * same bytes over the exact same harness DO relabel a connection.
   */
  @Test
  @Timeout(30)
  @DisplayName("N-PXSPOOF: a trusted forwarder's PROXY header still sets the peer label")
  void aTrustedForwardersHeaderIsHonoured() throws Exception {
    List<String> labels = new CopyOnWriteArrayList<>();
    try (RelayServer relay = proxyRelay(labels)) {
      relay.start();
      assertTrue(
          connectAndHandshake(relay.port(), true, labels, 5_000),
          "a trusted proxied peer handshakes");
      awaitLabel(labels, 5_000);
      assertTrue(
          labels.stream().anyMatch(l -> l.contains(FORGED_HOST)),
          "the claimed client endpoint becomes the peer label when the forwarder is trusted;"
              + " labels were "
              + labels);
    }
  }

  /**
   * <b>−</b> The finding. With the trusted set narrowed to a forwarder network this peer is not on,
   * its PROXY header must not become its identity. The claimed endpoint must never reach the
   * consumer registry.
   */
  @Test
  @Timeout(30)
  @DisplayName("N-PXSPOOF: an untrusted peer cannot forge its label with a PROXY header")
  void anUntrustedPeerCannotForgeItsLabel() throws Exception {
    List<String> labels = new CopyOnWriteArrayList<>();
    try (RelayServer relay = proxyRelay(labels)) {
      relay.proxyTrustedSources(List.of("10.0.0.0/8")); // the real forwarder; loopback is not it
      relay.start();
      connectAndHandshake(relay.port(), true, labels, 2_000);
      assertFalse(
          labels.stream().anyMatch(l -> l.contains(FORGED_HOST)),
          "a peer that is not a trusted forwarder must never be labelled by its own PROXY header;"
              + " labels were "
              + labels);
    }
  }

  /**
   * <b>+</b> The narrowed trust list is a decision about the HEADER, not a ban on the peer: the same
   * untrusted source, sending no header, handshakes and is labelled by its socket address.
   */
  @Test
  @Timeout(30)
  @DisplayName("N-PXSPOOF: an untrusted peer without a header is served as a direct peer")
  void anUntrustedPeerWithoutAHeaderIsServedNormally() throws Exception {
    List<String> labels = new CopyOnWriteArrayList<>();
    try (RelayServer relay = proxyRelay(labels)) {
      relay.proxyTrustedSources(List.of("10.0.0.0/8"));
      relay.start();
      assertTrue(
          connectAndHandshake(relay.port(), false, labels, 5_000),
          "narrowing the PROXY trust set must not refuse ordinary direct peers");
      awaitLabel(labels, 5_000);
      assertTrue(
          labels.stream().anyMatch(l -> l.contains("127.0.0.1")),
          "an un-proxied peer keeps its socket address as its identity; labels were " + labels);
    }
  }

  /** The default trusted set: where a balancer actually sits, and nowhere else. */
  @Test
  @DisplayName("N-PXSPOOF: the default trusted set is loopback plus the private ranges")
  void theDefaultTrustedSetIsLoopbackAndPrivateRanges() throws Exception {
    List<String> labels = new CopyOnWriteArrayList<>();
    try (RelayServer relay = proxyRelay(labels)) {
      assertTrue(relay.acceptsProxyHeaderFrom(InetAddress.getByName("127.0.0.1")), "loopback");
      assertTrue(relay.acceptsProxyHeaderFrom(InetAddress.getByName("::1")), "IPv6 loopback");
      assertTrue(relay.acceptsProxyHeaderFrom(InetAddress.getByName("10.1.2.3")), "10/8");
      assertTrue(relay.acceptsProxyHeaderFrom(InetAddress.getByName("172.16.9.9")), "172.16/12");
      assertTrue(relay.acceptsProxyHeaderFrom(InetAddress.getByName("192.168.5.5")), "192.168/16");
      assertTrue(relay.acceptsProxyHeaderFrom(InetAddress.getByName("169.254.1.1")), "link-local");
      assertTrue(relay.acceptsProxyHeaderFrom(InetAddress.getByName("fd00::1")), "IPv6 ULA");

      assertFalse(relay.acceptsProxyHeaderFrom(InetAddress.getByName("203.0.113.7")), "public v4");
      assertFalse(relay.acceptsProxyHeaderFrom(InetAddress.getByName("8.8.8.8")), "public v4");
      assertFalse(relay.acceptsProxyHeaderFrom(InetAddress.getByName("2001:db8::1")), "public v6");
      // 172.32/12 is NOT private — the classic off-by-one in a hand-rolled RFC1918 check.
      assertFalse(relay.acceptsProxyHeaderFrom(InetAddress.getByName("172.32.0.1")), "172.32/12");
    }
  }

  /** An explicit CIDR list replaces the default entirely — including a public forwarder. */
  @Test
  @DisplayName("N-PXSPOOF: an explicit trusted CIDR replaces the default set")
  void anExplicitTrustedCidrReplacesTheDefault() throws Exception {
    List<String> labels = new CopyOnWriteArrayList<>();
    try (RelayServer relay = proxyRelay(labels)) {
      relay.proxyTrustedSources(List.of("203.0.113.0/24"));
      assertTrue(relay.acceptsProxyHeaderFrom(InetAddress.getByName("203.0.113.7")), "in the CIDR");
      assertFalse(
          relay.acceptsProxyHeaderFrom(InetAddress.getByName("203.0.114.7")), "outside the CIDR");
      assertFalse(
          relay.acceptsProxyHeaderFrom(InetAddress.getByName("127.0.0.1")),
          "an explicit list REPLACES the default — loopback is no longer implicitly trusted");

      relay.proxyTrustedSources(List.of()); // empty restores the default
      assertTrue(
          relay.acceptsProxyHeaderFrom(InetAddress.getByName("127.0.0.1")),
          "an empty list restores the default trusted set");
    }
  }
}
