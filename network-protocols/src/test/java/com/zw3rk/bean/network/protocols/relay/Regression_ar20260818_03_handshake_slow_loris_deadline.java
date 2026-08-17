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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * BEAN-AR-20260818-03 (2026-08-18 full-codebase adversarial review) — <b>the handshake slow-loris
 * guard must be a total deadline, not a per-read socket timeout.</b>
 *
 * <p>{@code socket.setSoTimeout(handshakeTimeoutMillis)} bounds one {@code read()}: any read that
 * returns ≥ 1 byte restarts the window, and the handshake receive itself had no total deadline at
 * all. So a peer sending one byte per window never trips the timeout and holds a global + per-IP
 * connection slot until the handshake channel's 5 760-byte reassembly cap tears the link — ≈ 15.8 h,
 * instantly renewable. Eight source IPs × {@code MAX_CONNECTIONS_PER_IP} then park all {@code
 * MAX_CONNECTIONS} slots and every legitimate inbound peer is refused; where the per-IP cap is
 * waived (loopback / the reverse-SSH tunnel that carries production inbound) a single source holds
 * the whole surface.
 *
 * <p>The tests assert the BOUND — that the relay <em>closes</em> a connection which has outlived the
 * total handshake budget — never a duration. Each individual read in the dribble below lands well
 * inside the (much longer) per-read timeout, so only a total deadline can end it; without one the
 * relay never closes us and the {@code @Timeout} fires.
 */
final class Regression_ar20260818_03_handshake_slow_loris_deadline {

  private static final long MAGIC = 42L;

  /** A dormant chain reader — no handshake here ever completes, so it is never queried. */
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
    public Optional<ChainReader.ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.empty();
    }
  }

  /**
   * A valid-but-never-terminating CBOR prefix for the handshake proposal: {@code [0, {} …} with the
   * map left indefinite, so every further byte extends a well-formed incomplete prefix and the
   * proposal can never decode. This is the attacker's message, sent one byte per SDU.
   */
  private static final byte[] PROPOSAL_PREFIX = {(byte) 0x82, 0x00, (byte) 0xBF};

  /**
   * The dribble. Each byte arrives far inside the 10 s per-read window, so {@code SO_TIMEOUT} never
   * fires; only the total deadline can end the connection.
   */
  @Test
  @Timeout(60)
  void aDribblingPeerIsDroppedByTheTotalHandshakeDeadline() throws IOException {
    try (RelayServer relay = new RelayServer(0, MAGIC, StubReader.INSTANCE)) {
      relay.handshakeTimeoutMillis(10_000); // the per-read window: generous, and never tripped
      relay.handshakeDeadlineMillis(500); // the total budget under test
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", relay.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        MuxChannel handshake = mux.channel(MiniProtocolId.HANDSHAKE);

        // Up to ~10 s of dribbling at 100 ms/byte — 100 reads, every one inside the 10 s per-read
        // window, and 20x the total deadline. The assertion is that the relay closed us, not when.
        boolean dropped = false;
        for (int i = 0; i < 100 && !dropped; i++) {
          try {
            handshake.send(new byte[] {PROPOSAL_PREFIX[i % PROPOSAL_PREFIX.length]});
          } catch (RuntimeException closed) {
            dropped = true; // the bearer is gone — the relay dropped us mid-dribble
            break;
          }
          dropped = !handshake.isOpen();
          if (!dropped) {
            try {
              Thread.sleep(100);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new IllegalStateException(e);
            }
          }
        }
        assertTrue(
            dropped,
            "a peer that dribbles one byte per read window must be dropped by the TOTAL handshake"
                + " deadline; the per-read SO_TIMEOUT alone never fires and the slot is held for"
                + " hours");
      }
    }
  }

  /**
   * The deadline must not cost a conforming peer its handshake: a normal one-round-trip negotiation
   * still succeeds with the deadline armed (here deliberately short — a real peer has 30 s).
   */
  @Test
  @Timeout(30)
  void aConformingPeerStillCompletesTheHandshakeWithTheDeadlineArmed() throws IOException {
    try (RelayServer relay = new RelayServer(0, MAGIC, StubReader.INSTANCE)) {
      relay.handshakeDeadlineMillis(5_000);
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", relay.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC),
            "an honest single-round-trip handshake is unaffected by the total deadline");
      }
    }
  }
}
