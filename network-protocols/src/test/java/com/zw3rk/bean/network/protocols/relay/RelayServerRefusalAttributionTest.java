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
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Plan B step B5: dispatch must not weaken the existing peer-attribution of a refused handshake.
 * {@link RelayServer#serve} still records a refused handshake through the SAME {@link
 * com.zw3rk.bean.network.protocols.handshake.HandshakeServer#decide} reason string it always
 * has — decide() names the magic it was asked to match (the dispatched network, or the primary
 * when {@code dispatchMagic} found no owned match) alongside what the peer offered — so a foreign
 * magic dial is still a magic-bearing, peer-attributable violation after B3's restructuring.
 */
final class RelayServerRefusalAttributionTest {

  private static ChainReader tipReader(long blockNo) {
    Tip tip = new Tip(Point.ORIGIN, blockNo);
    return new ChainReader() {
      @Override
      public Tip tip() {
        return tip;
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

  @Test
  @Timeout(15)
  void foreignMagicDialRecordsAMagicBearingViolation() throws Exception {
    long primaryMagic = 2L;
    long foreignMagic = 999L;
    CountDownLatch recorded = new CountDownLatch(1);
    AtomicReference<ProtocolViolation> violation = new AtomicReference<>();
    try (RelayServer relay = new RelayServer(0, primaryMagic, tipReader(1))) {
      relay.violationLog(
          ProtocolViolationLog.counting(
              v -> {
                violation.set(v);
                recorded.countDown();
              }));
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", relay.port()), 5_000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        HandshakeResult hs =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), foreignMagic);
        assertInstanceOf(HandshakeResult.Refused.class, hs);
      }

      // The client sees the refusal bytes as soon as decide() sends them, which can race the
      // server thread's own violations.record(...) a moment later — wait for it explicitly rather
      // than assuming ordering.
      assertTrue(
          recorded.await(5, TimeUnit.SECONDS), "the server must record the refusal as a violation");
      String detail = violation.get().detail();
      assertTrue(
          detail.contains("network magic " + primaryMagic),
          "names the magic the listener expected: " + detail);
      assertTrue(
          detail.contains("magic(s) [" + foreignMagic + "]"),
          "names the peer's offered (foreign) magic: " + detail);
    }
  }
}
