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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Round 11 item 1: a session to a peer whose chain is still empty stays open, as upstream does.
 * The server intersects at Origin, answers the first RequestNext with the rollback to the
 * intersection, then parks (AwaitReply) instead of ending the responder — and rolls block 0
 * forward when it lands, with no reconnect. Before the fix the server ended the responder on the
 * second RequestNext (DIFF-1: an origin cursor on a store that holds nothing is unserveable), the
 * mux collapsed, and the peer redialled every few seconds — so block 0 waited for the next
 * redial.
 */
final class ChainDbChainReaderEmptyChainSessionTest {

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

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  @Test
  @Timeout(30)
  void emptyGenesisNodeKeepsTheSessionThroughAwaitReplyAndDeliversBlockZero(@TempDir Path dir)
      throws Exception {
    byte[] header0 = new byte[] {11};
    byte[] body0 = new byte[] {0};
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    try {
      // The N2N server reader on a snapshot-less, unpruned (genesis-rooted) boot.
      ChainDbChainReader reader = new ChainDbChainReader(db, false, null, true);

      PipedInputStream clientIn = new PipedInputStream(1 << 16);
      PipedInputStream serverIn = new PipedInputStream(1 << 16);
      clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
      serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
      clientMux.start();
      serverMux.start();

      Thread serverThread =
          Thread.ofVirtual()
              .start(
                  () ->
                      new ChainSyncServer(
                              serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC), reader)
                          .run());

      ChainSyncClient client = new ChainSyncClient(clientMux.channel(MiniProtocolId.CHAIN_SYNC));

      // FindIntersect [Origin] -> IntersectFound Origin (tip Origin).
      ChainSyncMessage found = client.findIntersect(List.of(Point.ORIGIN));
      ChainSyncMessage.IntersectFound intersect =
          assertInstanceOf(ChainSyncMessage.IntersectFound.class, found);
      assertTrue(intersect.point().isOrigin(), "empty store intersects at origin");
      assertTrue(intersect.tip().point().isOrigin(), "empty store reports the origin tip");

      // First RequestNext -> the rollback to the intersection.
      ChainSyncMessage rollback = client.requestNext();
      ChainSyncMessage.RollBackward back =
          assertInstanceOf(ChainSyncMessage.RollBackward.class, rollback);
      assertTrue(back.point().isOrigin(), "first RequestNext rolls back to the intersection");

      // Second RequestNext parks (AwaitReply); block 0 forges while parked and is rolled
      // forward on the SAME session — no reconnect, no redial wait.
      AtomicReference<ChainSyncMessage> reply = new AtomicReference<>();
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread follower =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      reply.set(client.requestNext());
                    } catch (Throwable t) {
                      failure.set(t);
                    }
                  });
      // Let the server consume the RequestNext and park before block 0 lands.
      Thread.sleep(500);
      db.addBlock(new ChainDb.Block(0, 0, hash(0), new byte[0], header0, body0));
      follower.join(10_000);

      if (failure.get() != null) {
        throw new AssertionError(
            "the session must survive an empty chain (server ended the responder instead)",
            failure.get());
      }
      ChainSyncMessage.RollForward forward =
          assertInstanceOf(
              ChainSyncMessage.RollForward.class,
              reply.get(),
              "block 0 arrives as RollForward on the parked session");
      assertArrayEquals(header0, forward.header(), "block 0 header streamed verbatim");
      assertTrue(serverThread.isAlive(), "the responder stays up after delivering block 0");
    } finally {
      db.close();
    }
  }
}
