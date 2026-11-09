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

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharing;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD7: the inbound PeerSharing responder ran under the fatal MUX-W2 wrapper, so one legal {@code
 * MsgDone} (or any single violation) from an inbound peer closed the whole mux and killed the
 * ChainSync/BlockFetch/KeepAlive diffusion multiplexed on that bearer. PeerSharing is additive: its
 * end must leave the bearer serving.
 */
final class Regression_zd7_peer_sharing_done_keeps_the_bearer {

  private static final long MAGIC = 42L;

  private static ChainReader reader() {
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

  private static Mux dial(RelayServer relay) throws Exception {
    Socket socket = new Socket();
    socket.connect(LoopbackBind.address(relay.port()), 5000);
    Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
    mux.start();
    assertInstanceOf(
        HandshakeResult.Accepted.class,
        HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));
    return mux;
  }

  @Test
  @Timeout(30)
  void peerSharingDoneLeavesKeepAliveServing() throws Exception {
    try (RelayServer relay = new RelayServer(
            LoopbackBind.serverSocket(),
            MAGIC,
            reader(),
            null,
            (base, peer) -> base,
            p -> {},
            p -> {},
            256,
            false,
            false)) {
      relay.servePeerSharing(limit -> List.of());
      relay.start();
      Mux client = dial(relay);
      var sharing = client.channel(MiniProtocolId.PEER_SHARING);
      sharing.send(PeerSharing.done());
      // The responder has now ended. Give it a moment, then prove the bearer still answers.
      Thread.sleep(300);
      new KeepAliveClient(client.channel(MiniProtocolId.KEEP_ALIVE)).probe(7);
      assertFalse(client.isClosed(), "the bearer must survive a PeerSharing MsgDone");
    }
  }
}
