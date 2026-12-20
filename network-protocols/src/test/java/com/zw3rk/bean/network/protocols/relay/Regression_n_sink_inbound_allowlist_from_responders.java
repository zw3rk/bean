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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (N-SINK, third bound) — <b>the inbound allowlist must come from the responders this
 * listener actually starts, not from the full set an N2N bearer may carry</b>.
 *
 * <p>{@code Mux.N2N_PROTOCOLS} admits bean-local LeiosAnnounce(0x4C01) and LeiosBlockNotify(0x4C02). Nothing on the
 * inbound path responds to either — bean speaks them only as an outbound client — so each was a
 * 16 MiB reassembly buffer an unauthenticated peer could fill and walk away from, 32 MiB of pure
 * sink per connection before the M-bit's other side is counted.
 *
 * <p>Each test below sends one SDU and then asks the same question: is the bearer still up? An id
 * with a responder must survive; an id with none must be refused at the framing layer, as any other
 * invalid id already is.
 */
final class Regression_n_sink_inbound_allowlist_from_responders {

  private static final long MAGIC = 42L;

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

  /**
   * Handshake, then push one SDU on {@code protocolId}, then report whether the bearer survived.
   * A refused id is a fatal framing violation, so the server closes and the client sees EOF.
   */
  private static boolean bearerSurvivesSduOn(RelayServer relay, int protocolId) throws IOException {
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), relay.port()), 5000);
      Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
      mux.start();
      try {
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC),
            "the handshake itself must always be served");
        // An INCOMPLETE CBOR item (array(2), no elements yet). Deliberately not a decodable
        // message: a malformed one would be a protocol violation on a SERVED id and would tear the
        // bearer down for a reason that has nothing to do with the allowlist. This way the only
        // thing that can close the connection is the framing-layer id check itself, and an admitted
        // id simply leaves the bytes buffered for a responder that is still waiting.
        mux.channel(protocolId).send(new byte[] {(byte) 0x82});
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!mux.isClosed() && System.nanoTime() < deadline) {
          Thread.sleep(20);
        }
        return !mux.isClosed();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(interrupted);
      } finally {
        mux.close();
      }
    }
  }

  private static RelayServer relay() throws IOException {
    RelayServer relay = new RelayServer(0, MAGIC, StubReader.INSTANCE);
    // The probe idles 10 s after its SDU, which is exactly the server's default handshake read
    // timeout. The ingress read already in flight when the handshake completes still observes that
    // timeout (RelayServer#steadyStateReadTimeoutMillis), and a read that starts before the
    // serving thread's setSoTimeout(steady) does too. On a loaded runner the server then reaped
    // the idle bearer a few ms before the probe's deadline and a served id looked refused. Keep
    // the server's idle reaping out of the observation window; what is asserted is unchanged.
    relay.handshakeTimeoutMillis(120_000);
    return relay;
  }

  /**
   * <b>−</b> The finding: an id the N2N set admits but this listener never responds to. Before the
   * fix the SDU was buffered into a channel no thread would ever read.
   */
  @Test
  @Timeout(60)
  @DisplayName("N-SINK: an admitted-but-unanswered Leios id is refused at the framing layer")
  void anUnansweredLeiosIdIsRefused() throws Exception {
    try (RelayServer relay = relay()) {
      relay.start();
      assertFalse(
          bearerSurvivesSduOn(relay, MiniProtocolId.LEIOS_ANNOUNCE.number()),
          "bean-local LeiosAnnounce has no inbound responder: it must not be a sink");
      assertFalse(
          bearerSurvivesSduOn(relay, MiniProtocolId.LEIOS_BLOCK_NOTIFY.number()),
          "bean-local LeiosBlockNotify has no inbound responder either");
    }
  }

  /**
   * <b>−</b> With no Leios store wired there is no Leios responder at all, so even the ids this
   * listener CAN serve are not admitted on a connection it would not serve them on.
   */
  @Test
  @Timeout(60)
  @DisplayName("N-SINK: the Leios pair is refused when no Leios store is wired")
  void theLeiosPairIsRefusedWithoutAStore() throws Exception {
    try (RelayServer relay = relay()) {
      relay.start();
      assertFalse(
          bearerSurvivesSduOn(relay, DemoLeiosNotify.MINI_PROTOCOL_ID),
          "no store ⇒ no notify responder ⇒ not admitted");
      assertFalse(
          bearerSurvivesSduOn(relay, DemoLeiosFetch.MINI_PROTOCOL_ID),
          "no store ⇒ no fetch responder ⇒ not admitted");
    }
  }

  /**
   * <b>+</b> Wire the store and the pair is admitted again — the allowlist tracks the responders,
   * it is not a blanket ban on the Leios range. Without this the negative above would be satisfied
   * by simply dropping Leios.
   */
  @Test
  @Timeout(60)
  @DisplayName("N-SINK: the Leios pair is admitted once a Leios store is wired")
  void theLeiosPairIsAdmittedWithAStore() throws Exception {
    try (RelayServer relay = relay()) {
      relay.leiosRelay(new LeiosRelayStore());
      relay.start();
      assertTrue(
          bearerSurvivesSduOn(relay, DemoLeiosNotify.MINI_PROTOCOL_ID),
          "a wired store starts the notify responder, so its id must be admitted");
      assertTrue(
          bearerSurvivesSduOn(relay, DemoLeiosFetch.MINI_PROTOCOL_ID),
          "and the fetch responder likewise");
      assertFalse(
          bearerSurvivesSduOn(relay, MiniProtocolId.LEIOS_ANNOUNCE.number()),
          "a wired store does NOT make the unanswered ids servable");
    }
  }

  /** <b>+</b> The four unconditional responders are always admitted. */
  @Test
  @Timeout(60)
  @DisplayName("N-SINK: the always-served mini-protocols are unaffected")
  void theAlwaysServedProtocolsAreUnaffected() throws Exception {
    try (RelayServer relay = relay()) {
      relay.start();
      assertTrue(
          bearerSurvivesSduOn(relay, MiniProtocolId.CHAIN_SYNC.number()), "chain-sync is served");
      assertTrue(
          bearerSurvivesSduOn(relay, MiniProtocolId.BLOCK_FETCH.number()), "block-fetch is served");
      assertTrue(
          bearerSurvivesSduOn(relay, MiniProtocolId.KEEP_ALIVE.number()), "keep-alive is served");
    }
  }
}
