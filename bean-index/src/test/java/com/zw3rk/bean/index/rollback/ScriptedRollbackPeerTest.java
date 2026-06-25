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
package com.zw3rk.bean.index.rollback;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

final class ScriptedRollbackPeerTest {

  private static final long MAGIC = 2L;

  @Test
  @Timeout(20)
  void emitsCursorRollbackThenForwardsThenRealRollbackAndServesBlocks() throws IOException {
    RollbackWindowChainReader reader = new RollbackWindowChainReader(blocks(4));
    List<String> events = new ArrayList<>();

    try (ScriptedRollbackPeer peer =
        new ScriptedRollbackPeer(0, MAGIC, reader, reader.firstPoint(), 2, 0, events::add)) {
      peer.start();
      try (Mux mux = Mux.connectTcp("localhost", peer.port(), 5_000, 10_000)) {
        HandshakeResult handshake =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
        assertInstanceOf(HandshakeResult.Accepted.class, handshake);

        ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
        ChainSyncMessage.IntersectFound found =
            assertInstanceOf(
                ChainSyncMessage.IntersectFound.class,
                chainSync.findIntersect(List.of(reader.firstPoint())));
        assertEquals(reader.firstPoint(), found.point());

        ChainSyncMessage.RollBackward cursorRollback =
            assertInstanceOf(ChainSyncMessage.RollBackward.class, chainSync.requestNext());
        assertEquals(reader.firstPoint(), cursorRollback.point());

        ChainSyncMessage.RollForward forward1 =
            assertInstanceOf(ChainSyncMessage.RollForward.class, chainSync.requestNext());
        assertArrayEquals(header(1), forward1.header());

        ChainSyncMessage.RollForward forward2 =
            assertInstanceOf(ChainSyncMessage.RollForward.class, chainSync.requestNext());
        assertArrayEquals(header(2), forward2.header());

        ChainSyncMessage.RollBackward realRollback =
            assertInstanceOf(ChainSyncMessage.RollBackward.class, chainSync.requestNext());
        assertEquals(reader.firstPoint(), realRollback.point());
        assertEquals(reader.firstBlockNo(), realRollback.tip().blockNo());

        BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
        List<byte[]> fetched =
            blockFetch.fetchRange(reader.pointAtWindowIndex(1), reader.pointAtWindowIndex(2));
        assertEquals(2, fetched.size());
        assertArrayEquals(wrapped(body(1)), fetched.get(0));
        assertArrayEquals(wrapped(body(2)), fetched.get(1));
      }
    }

    List<String> kinds = events.stream().map(ScriptedRollbackPeerTest::kind).toList();
    assertEquals(
        List.of("intersect", "cursor-rollback", "roll-forward", "roll-forward", "roll-backward"),
        kinds);
  }

  @Test
  @Timeout(10)
  void rejectsRollbackDrillWithoutAForwardBeforeRollback() {
    RollbackWindowChainReader reader = new RollbackWindowChainReader(blocks(2));

    assertThrows(
        IllegalArgumentException.class,
        () -> new ScriptedRollbackPeer(0, MAGIC, reader, reader.firstPoint(), 0, 0, ignored -> {}));
  }

  @Test
  @Timeout(10)
  void rejectsForwardCountPastAvailableWindow() {
    RollbackWindowChainReader reader = new RollbackWindowChainReader(blocks(2));

    assertThrows(
        IllegalArgumentException.class,
        () -> new ScriptedRollbackPeer(0, MAGIC, reader, reader.firstPoint(), 2, 0, ignored -> {}));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ScriptedRollbackChainSyncServer(
                null, reader, reader.firstPoint(), 2, 0, ignored -> {}));
  }

  private static List<RollbackWindowChainReader.Block> blocks(int count) {
    List<RollbackWindowChainReader.Block> blocks = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      blocks.add(new RollbackWindowChainReader.Block(i, 100L * i, hash(i), header(i), body(i)));
    }
    return blocks;
  }

  private static byte[] hash(int i) {
    byte[] hash = new byte[32];
    hash[31] = (byte) i;
    return hash;
  }

  private static byte[] header(int i) {
    return new CborWriter().writeBytes(("hdr" + i).getBytes()).toByteArray();
  }

  private static byte[] body(int i) {
    return new CborWriter().writeBytes(("blk" + i).getBytes()).toByteArray();
  }

  private static byte[] wrapped(byte[] raw) {
    return new CborWriter().writeCborInCbor(raw).toByteArray();
  }

  private static String kind(String event) {
    String[] fields = event.split("\t");
    assertTrue(fields.length >= 2, "event line contains a kind: " + event);
    return fields[1];
  }
}
