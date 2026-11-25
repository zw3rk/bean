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
import java.io.IOException;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The steady read timeout must be in force before the handshake accept is written, so a read that
 * follows the peer's first post-handshake SDU does not carry the (shorter) handshake timeout.
 *
 * <p>The positive test is deterministic after the fix but only a sentinel before it (the race
 * window is the gap between the accept write and {@code setSoTimeout(steady)}). The negative test
 * pins that the handshake timeout still governs a peer that never completes the handshake.
 */
final class Regression_relay_steady_timeout_applies_before_accept {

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
    public Optional<ChainReader.ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.empty();
    }
  }

  @Test
  @Timeout(60)
  void aPeerIdlingPastTheHandshakeTimeoutAfterOneSduStaysConnected()
      throws IOException, InterruptedException {
    try (RelayServer relay = LoopbackBind.relay(MAGIC, StubReader.INSTANCE)) {
      relay.handshakeTimeoutMillis(2_000);
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(LoopbackBind.address(relay.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));
        // An incomplete CBOR item on a served id: buffered, never a protocol violation.
        mux.channel(MiniProtocolId.CHAIN_SYNC).send(new byte[] {(byte) 0x82});
        Thread.sleep(6_000); // 3x the handshake timeout, far below the 300 s steady one
        assertFalse(mux.isClosed(), "the steady timeout, not the handshake one, governs here");
        mux.channel(MiniProtocolId.CHAIN_SYNC).send(new byte[] {0x00});
        Thread.sleep(200);
        assertFalse(mux.isClosed(), "the bearer must still be open after the second SDU");
        mux.close();
      }
    }
  }

  @Test
  @Timeout(30)
  void aPeerThatNeverHandshakesIsClosedAtTheHandshakeTimeout()
      throws IOException, InterruptedException {
    try (RelayServer relay = LoopbackBind.relay(MAGIC, StubReader.INSTANCE)) {
      relay.handshakeTimeoutMillis(2_000);
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(LoopbackBind.address(relay.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        long start = System.nanoTime();
        while (!mux.isClosed() && System.nanoTime() - start < 15_000_000_000L) {
          Thread.sleep(20);
        }
        long ms = (System.nanoTime() - start) / 1_000_000L;
        assertTrue(mux.isClosed(), "a silent pre-handshake peer must be closed");
        assertTrue(ms >= 1_500 && ms < 8_000, "closed at ~2 s (handshake), not steady: " + ms);
        mux.close();
      }
    }
  }
}
