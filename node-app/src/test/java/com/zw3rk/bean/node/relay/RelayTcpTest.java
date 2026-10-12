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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.relay.NodeAppLoopbackBind;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.net.Socket;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The full live relay: a second node connects to us over a real TCP socket, negotiates the
 * handshake, and syncs our chain (ChainSync headers + BlockFetch bodies) served from a real ChainDb
 * — the M2.7 "a second node syncs from us" acceptance, over loopback TCP.
 */
final class RelayTcpTest {

  private static final long MAGIC = 2; // Preview

  private static byte[] hash(int i) {
    byte[] h = new byte[32];
    h[31] = (byte) i;
    return h;
  }

  private static byte[] header(int i) {
    return new CborWriter().writeBytes(("hdr" + i).getBytes()).toByteArray();
  }

  private static byte[] body(int i) {
    return new CborWriter().writeBytes(("blk" + i).getBytes()).toByteArray();
  }

  private static Point point(int i) {
    return Point.at(100L * i, hash(i));
  }

  @Test
  @Timeout(30)
  void aSecondNodeSyncsFromUsOverTcp(@TempDir Path dir) throws IOException {
    int n = 5;
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    for (int i = 0; i < n; i++) {
      byte[] prev = i == 0 ? new byte[0] : hash(i - 1);
      chainDb.addBlock(new ChainDb.Block(i, 100L * i, hash(i), prev, header(i), body(i)));
    }

    try (RelayServer relay = NodeAppLoopbackBind.relay(MAGIC, new ChainDbChainReader(chainDb))) {
      relay.start();

      try (Socket socket = new Socket()) {
        socket.connect(NodeAppLoopbackBind.address(relay.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();

        // Negotiate the handshake with the relay over the real connection.
        HandshakeResult handshake =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
        HandshakeResult.Accepted accepted =
            assertInstanceOf(HandshakeResult.Accepted.class, handshake);
        assertEquals(MAGIC, accepted.data().networkMagic());

        // ChainSync: follow the relay's whole chain from origin.
        ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
        assertInstanceOf(
            ChainSyncMessage.IntersectFound.class, chainSync.findIntersect(List.of(Point.ORIGIN)));
        assertInstanceOf(ChainSyncMessage.RollBackward.class, chainSync.requestNext());
        for (int i = 0; i < n; i++) {
          ChainSyncMessage.RollForward forward =
              assertInstanceOf(ChainSyncMessage.RollForward.class, chainSync.requestNext());
          assertArrayEquals(header(i), forward.header(), "header " + i + " over TCP");
        }

        // BlockFetch: fetch the whole range over the same connection.
        BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
        List<byte[]> blocks = blockFetch.fetchRange(point(0), point(n - 1));
        assertEquals(n, blocks.size());
        for (int i = 0; i < n; i++) {
          assertArrayEquals(new CborWriter().writeCborInCbor(body(i)).toByteArray(), blocks.get(i));
        }
        mux.close();
      }
    }
  }
}
