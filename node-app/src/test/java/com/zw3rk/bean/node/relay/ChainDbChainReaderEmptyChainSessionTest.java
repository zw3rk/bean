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
import com.zw3rk.bean.storage.ChainExtension;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Path;
import java.util.List;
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

      // Second RequestNext parks: the server answers AwaitReply (MustReply) instead of ending
      // the session. L2 pins the parked message itself — no sleep: the reply below is the
      // server's answer to this request, so block 0 can only land after the park is observed.
      // Block 0 then forges while parked and is rolled forward on the SAME session — no
      // reconnect, no redial wait.
      client.sendRequestNext();
      assertInstanceOf(
          ChainSyncMessage.AwaitReply.class,
          client.receiveNext(),
          "an empty store parks the session (AwaitReply) instead of ending it");
      db.addBlock(new ChainDb.Block(0, 0, hash(0), new byte[0], header0, body0));
      ChainSyncMessage.RollForward forward =
          assertInstanceOf(
              ChainSyncMessage.RollForward.class,
              client.receiveNext(),
              "block 0 arrives as RollForward on the parked session");
      assertArrayEquals(header0, forward.header(), "block 0 header streamed verbatim");
      assertTrue(serverThread.isAlive(), "the responder stays up after delivering block 0");
    } finally {
      db.close();
    }
  }

  /**
   * L2 (round-11 review): a rollback back to an empty chain parks instead of ending the session,
   * as upstream does (a switch back to genesis rolls the follower back, then blocks). The peer
   * sits at block 0 while the store rolls back to Origin: the server rolls the peer back to
   * Origin, parks (AwaitReply) on the empty store, and rolls the replacement block 0 forward —
   * all on the same session.
   */
  @Test
  @Timeout(30)
  void rollbackToAnEmptyChainParksAndDeliversTheReplacementBlockZero(@TempDir Path dir)
      throws Exception {
    byte[] header0 = new byte[] {11};
    byte[] body0 = new byte[] {0};
    byte[] header0b = new byte[] {12};
    byte[] body0b = new byte[] {1};
    // Origin-bootstrapped, so a rollback to Origin is admitted (a snapshot-booted store would
    // refuse it and keep block 0).
    ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            2,
            new ChainExtension.Parent(-1, -1, new byte[0]),
            false);
    try {
      db.addBlock(new ChainDb.Block(0, 0, hash(0), new byte[0], header0, body0));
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

      // Intersect at block 0, roll back to it, then park at the tip (AwaitReply).
      ChainSyncMessage found = client.findIntersect(List.of(Point.at(0, hash(0))));
      ChainSyncMessage.IntersectFound intersect =
          assertInstanceOf(ChainSyncMessage.IntersectFound.class, found);
      assertArrayEquals(hash(0), intersect.point().hash(), "intersect at our block 0");
      ChainSyncMessage.RollBackward positioned =
          assertInstanceOf(
              ChainSyncMessage.RollBackward.class,
              client.requestNext(),
              "first RequestNext positions the cursor at the intersection");
      assertArrayEquals(hash(0), positioned.point().hash(), "positioned at block 0");
      client.sendRequestNext();
      assertInstanceOf(
          ChainSyncMessage.AwaitReply.class,
          client.receiveNext(),
          "parked at the tip before the rollback");

      // The chain rolls back to empty: the server rolls the peer back to Origin — it does not
      // end the session.
      assertTrue(
          db.rollbackTo(new byte[0]), "an origin rollback is admitted on a genesis-booted store");
      ChainSyncMessage.RollBackward backToOrigin =
          assertInstanceOf(
              ChainSyncMessage.RollBackward.class,
              client.receiveNext(),
              "the rollback reaches the peer as RollBackward(Origin) on the same session");
      assertTrue(backToOrigin.point().isOrigin(), "rolled back to Origin, not to a block");

      // The empty store parks again (AwaitReply), and the replacement block 0 arrives as
      // RollForward — still the same session, still no reconnect.
      client.sendRequestNext();
      assertInstanceOf(
          ChainSyncMessage.AwaitReply.class,
          client.receiveNext(),
          "the emptied store parks the session instead of ending it");
      db.addBlock(new ChainDb.Block(0, 0, hash(9), new byte[0], header0b, body0b));
      ChainSyncMessage.RollForward forward =
          assertInstanceOf(
              ChainSyncMessage.RollForward.class,
              client.receiveNext(),
              "the replacement block 0 arrives as RollForward on the parked session");
      assertArrayEquals(header0b, forward.header(), "the replacement header streamed verbatim");
      assertTrue(serverThread.isAlive(), "the responder stays up after the rollback cycle");
    } finally {
      db.close();
    }
  }
}
