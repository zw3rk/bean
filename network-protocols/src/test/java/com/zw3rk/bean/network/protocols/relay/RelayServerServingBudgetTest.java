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

import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Plan B step B4: a per-network POST-handshake serving sub-budget. The global {@link
 * RelayServer#connectionSlots} and per-IP cap are necessarily shared across every network a
 * listener dispatches across (they are spent before the peer's proposal reveals its magic — see
 * the class javadoc's "Multi-network dispatch" note), but once a network is known, a
 * misbehaving/overloaded network on a shared listener must not starve a sibling network's own
 * serving capacity.
 */
final class RelayServerServingBudgetTest {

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

  private static NetworkBinding binding(long magic, ChainReader reader, int maxServing) {
    return new NetworkBinding(
        magic,
        reader,
        null,
        (base, peer) -> base,
        peer -> {},
        peer -> {},
        ProtocolViolationLog.NOOP,
        // merge(A2.2 x B2): the binding now carries the tx-ingest REGISTRY, not a bare
        // onDead Runnable, so a served responder registers its session where the owner's
        // metrics scrape reads. A private instance keeps this test isolated from shared().
        new TxIngestActivity(System::nanoTime),
        null,
        null,
        maxServing);
  }

  @Test
  @Timeout(15)
  void oneNetworkAtItsCapDoesNotStarveTheSibling() throws Exception {
    // The primary is a third, never-dialed magic: both networks under test are secondaries added
    // via addNetwork, each capped at ONE concurrently-served peer.
    long unusedPrimaryMagic = 999L;
    long magicA = 10L;
    long magicB = 20L;
    try (RelayServer relay = new RelayServer(0, unusedPrimaryMagic, tipReader(0))) {
      relay.addNetwork(binding(magicA, tipReader(11), 1));
      relay.addNetwork(binding(magicB, tipReader(21), 1));
      relay.start();

      try (Socket a1 = new Socket();
          Socket a2 = new Socket();
          Socket b1 = new Socket()) {
        // A1 holds network A's one serving slot for the rest of this test.
        a1.connect(new InetSocketAddress("localhost", relay.port()), 5_000);
        Mux a1Mux = new Mux(new StreamBearer(a1.getInputStream(), a1.getOutputStream()));
        a1Mux.start();
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(a1Mux.channel(MiniProtocolId.HANDSHAKE), magicA));

        // A2: network A is at its serving cap (maxServing=1, held by A1) — refused, even though
        // its magic is perfectly valid and A1 never disconnects.
        a2.connect(new InetSocketAddress("localhost", relay.port()), 5_000);
        Mux a2Mux = new Mux(new StreamBearer(a2.getInputStream(), a2.getOutputStream()));
        a2Mux.start();
        assertInstanceOf(
            HandshakeResult.Refused.class,
            HandshakeClient.negotiate(a2Mux.channel(MiniProtocolId.HANDSHAKE), magicA));

        // B1: network B's own budget is untouched by A's exhaustion — accepted.
        b1.connect(new InetSocketAddress("localhost", relay.port()), 5_000);
        Mux b1Mux = new Mux(new StreamBearer(b1.getInputStream(), b1.getOutputStream()));
        b1Mux.start();
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(b1Mux.channel(MiniProtocolId.HANDSHAKE), magicB));

        a1Mux.close();
        a2Mux.close();
        b1Mux.close();
      }
    }
  }
}
