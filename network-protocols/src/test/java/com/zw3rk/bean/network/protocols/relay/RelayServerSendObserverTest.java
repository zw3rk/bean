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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchSendObservers;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** S3: the production RelayServer constructor consults the N2N send holder. */
final class RelayServerSendObserverTest {

  private static final long MAGIC = 42L;

  @AfterEach
  void tearDown() {
    BlockFetchSendObservers.reset();
  }

  @Test
  @Timeout(15)
  void relayServerPassesThePeerToTheInstalledObserver() throws Exception {
    Chain chain = new Chain();
    List<String> peers = new CopyOnWriteArrayList<>();
    List<byte[]> hashes = new CopyOnWriteArrayList<>();
    BlockFetchSendObservers.install(
        peer -> {
          peers.add(peer);
          return new BlockFetchServer.SendObserver() {
            @Override
            public void sendingBlock(byte[] blockHash) {
              hashes.add(blockHash == null ? null : blockHash.clone());
            }
          };
        });
    try (RelayServer relay = LoopbackBind.relay(MAGIC, chain)) {
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(LoopbackBind.address(relay.port()), 5_000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        try {
          mux.start();
          assertInstanceOf(
              HandshakeResult.Accepted.class,
              HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));
          List<byte[]> fetched =
              new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH))
                  .fetchRange(chain.point, chain.point);
          assertEquals(1, fetched.size());
        } finally {
          mux.close();
        }
      }
    }
    assertEquals(1, peers.size());
    assertFalse(peers.getFirst().isBlank());
    assertEquals(1, hashes.size());
    assertArrayEquals(chain.point.hash(), hashes.getFirst());
  }

  private static final class Chain implements ChainReader {
    final Point point;

    Chain() {
      byte[] hash = new byte[32];
      hash[31] = 4;
      point = Point.at(100, hash);
    }

    @Override
    public Tip tip() {
      return new Tip(point, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return Optional.of(Point.ORIGIN);
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      if (cursor.isOrigin()) {
        return Optional.of(new ServedHeader(point, new byte[] {1}));
      }
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point requested) {
      return point.equals(requested)
          ? Optional.of(new CborWriter().writeBytes("blk".getBytes()).toByteArray())
          : Optional.empty();
    }
  }
}
