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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end relay: a real {@link ChainDb} (some blocks settled into the ImmutableDb, some still in
 * the volatile fragment) is served through the {@link ChainDbChainReader} by both the ChainSync and
 * BlockFetch responders over a single mux connection. Our own clients sync the headers and fetch
 * the blocks back — a peer syncs from us as a relay, from real storage.
 */
final class RelayLoopbackTest {

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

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
  @Timeout(20)
  void peerSyncsAndFetchesFromOurChainDb(@TempDir Path dir) throws IOException {
    int n = 5;
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    for (int i = 0; i < n; i++) {
      byte[] prev = i == 0 ? new byte[0] : hash(i - 1);
      assertTrue(
          chainDb.addBlock(new ChainDb.Block(i, 100L * i, hash(i), prev, header(i), body(i))));
    }
    // k = 2, so blocks 0..2 settle into the ImmutableDb (ASYNC) and 3..4 are volatile.
    chainDb.awaitSettled();
    assertEquals(2, chainDb.immutable().tip().orElseThrow().blockNo());

    ChainDbChainReader reader = new ChainDbChainReader(chainDb);

    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Thread.ofVirtual()
        .start(
            new ChainSyncServer(serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC), reader)
                ::run);
    Thread.ofVirtual()
        .start(
            new BlockFetchServer(serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH), reader)
                ::run);

    // ChainSync: a peer follows our whole chain from origin, across the
    // immutable/volatile boundary, receiving each stored header verbatim.
    ChainSyncClient chainSync = new ChainSyncClient(clientMux.channel(MiniProtocolId.CHAIN_SYNC));
    assertInstanceOf(
        ChainSyncMessage.IntersectFound.class, chainSync.findIntersect(List.of(Point.ORIGIN)));
    assertInstanceOf(ChainSyncMessage.RollBackward.class, chainSync.requestNext());
    for (int i = 0; i < n; i++) {
      ChainSyncMessage.RollForward forward =
          assertInstanceOf(ChainSyncMessage.RollForward.class, chainSync.requestNext());
      assertArrayEquals(header(i), forward.header(), "header " + i + " served verbatim");
      assertEquals(n - 1, forward.tip().blockNo());
    }

    // BlockFetch: the peer fetches the whole range and gets each block back,
    // wrapped as #6.24(bytes), spanning both stores.
    BlockFetchClient blockFetch =
        new BlockFetchClient(clientMux.channel(MiniProtocolId.BLOCK_FETCH));
    List<byte[]> blocks = blockFetch.fetchRange(point(0), point(n - 1));
    assertEquals(n, blocks.size());
    for (int i = 0; i < n; i++) {
      assertArrayEquals(
          new CborWriter().writeCborInCbor(body(i)).toByteArray(), blocks.get(i), "block " + i);
    }
  }
}
