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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.node.follow.FollowBlock;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (review DIFF-1 — "parked" is not "following"): a ChainSync responder serving a
 * non-archival {@link WindowedChainReader} must not park FOREVER on a cursor it can never serve. A
 * cursor whose window entry the reader dropped — here by a {@code reanchorAhead} that jumped the
 * window PAST the peer's cursor — yields an empty {@code nextHeader} AND an empty {@code
 * rollbackPoint} (the anchor is now above the cursor). The old responder sent {@code AwaitReply}
 * and parked in MustReply with no protocol time limit, while the peer's keepalives kept the 300 s
 * reaper from ever firing — so the peer held a slot and inflated the {@code ext-parked} gauge
 * forever, never seeing a header.
 *
 * <p>The fix distinguishes AT-TIP (serveable — park) from UN-SERVEABLE (off our chain, no rollback
 * — end): an un-serveable cursor ENDS the responder, and MUX-W2 collapse forces the honest peer to
 * reconnect and re-intersect. These cases drive the real {@link ChainSyncServer} + {@link
 * ChainSyncClient} over a real in-memory mux against the real production {@link
 * WindowedChainReader} (no mocks).
 */
final class Regression_diff1_unserveable_cursor_ends_responder {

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

  /**
   * A 32-byte non-empty prev so the fixture chain is NOT genesis-rooted (a non-archival window).
   */
  private static byte[] prevRoot(int b) {
    byte[] p = new byte[32];
    Arrays.fill(p, (byte) b);
    return p;
  }

  private static FollowBlock stored(Blk b) {
    return new FollowBlock(
        b.blockNo(), b.slot(), b.headerHash(), b.prevHash(), b.ns8Header(), b.body());
  }

  /**
   * Wire a client↔server mux pair over piped streams and serve {@code window} over ChainSync; the
   * server responder ending collapses {@code serverMux} (mirroring the relay's MUX-W2), so the
   * peer's parked receive unblocks and it reconnects. Returns the client's ChainSync channel.
   */
  private ChainSyncClient startServer(WindowedChainReader window) throws Exception {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    ChainSyncServer server =
        new ChainSyncServer(serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC), window);
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                server.run();
              } finally {
                serverMux.close(); // MUX-W2: the responder ending collapses the connection
              }
            });
    return new ChainSyncClient(clientMux.channel(MiniProtocolId.CHAIN_SYNC));
  }

  @Test
  @Timeout(30)
  void anUnserveableCursorEndsTheResponderInsteadOfParkingForever() throws Exception {
    // A non-archival window holding [10..15] — the peer will intersect at its tip, block 15.
    List<Blk> chain = RelayChainFixtures.chainFrom(10, 6, prevRoot(0xAB), 5_000);
    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    for (Blk b : chain) {
      assertTrue(window.addBlock(stored(b)), "seed " + b.blockNo());
    }
    Blk tip = chain.get(chain.size() - 1); // block 15

    ChainSyncClient client = startServer(window);

    assertInstanceOf(
        ChainSyncMessage.IntersectFound.class, client.findIntersect(List.of(tip.point())));
    assertInstanceOf(ChainSyncMessage.RollBackward.class, client.requestNext()); // to the tip

    // The peer is caught up at the tip; this requestNext parks in MustReply (AwaitReply held open).
    CompletableFuture<ChainSyncMessage> parked = new CompletableFuture<>();
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                parked.complete(client.requestNext());
              } catch (Throwable t) {
                parked.completeExceptionally(t);
              }
            });
    Thread.sleep(500); // let the responder reach the tip and park

    // A re-anchor jumps the window forward PAST the peer's cursor (block 15), dropping the whole
    // tail — block 15 is now off our chain, below the new anchor, with no rollback we can offer.
    List<Blk> ahead = RelayChainFixtures.chainFrom(20, 1, prevRoot(0xCD), 9_000);
    assertTrue(
        window.reanchorAhead(
            ahead.get(0).blockNo(),
            ahead.get(0).slot(),
            ahead.get(0).headerHash(),
            ahead.get(0).prevHash(),
            ahead.get(0).ns8Header()),
        "re-anchor jumps the window forward past the peer's cursor");

    // GATE: the parked requestNext must NOT hang forever. The responder detects the un-serveable
    // cursor, ends, and the mux collapses — the peer's blocked receive throws. Before the fix this
    // parked in an unbounded MustReply and this get() timed out.
    ExecutionException ended =
        assertThrows(
            ExecutionException.class,
            () -> parked.get(10, TimeUnit.SECONDS),
            "the responder must END on an un-serveable cursor, not park forever (DIFF-1)");
    assertTrue(ended.getCause() instanceof RuntimeException, "ended via a connection collapse");
  }

  @Test
  @Timeout(30)
  void anAtTipCursorStillParksAndRollsForwardWhenTheChainGrows() throws Exception {
    // The control: an AT-TIP cursor (still on our chain) must STILL park and roll forward when the
    // window grows — the DIFF-1 fix must not turn a legitimate tip-follow into a spurious end.
    List<Blk> chain = RelayChainFixtures.chainFrom(10, 6, prevRoot(0xAB), 5_000); // 10..15
    WindowedChainReader window = new WindowedChainReader(1000, 1000);
    for (Blk b : chain) {
      assertTrue(window.addBlock(stored(b)), "seed " + b.blockNo());
    }
    Blk tip = chain.get(chain.size() - 1); // block 15

    ChainSyncClient client = startServer(window);

    assertInstanceOf(
        ChainSyncMessage.IntersectFound.class, client.findIntersect(List.of(tip.point())));
    assertInstanceOf(ChainSyncMessage.RollBackward.class, client.requestNext()); // to the tip

    CompletableFuture<ChainSyncMessage> next = new CompletableFuture<>();
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                next.complete(client.requestNext());
              } catch (Throwable t) {
                next.completeExceptionally(t);
              }
            });
    Thread.sleep(500); // park at the tip

    // The window grows by one linked block — the parked responder must roll it forward.
    List<Blk> grow =
        RelayChainFixtures.chainFrom(
            16, 1, tip.headerHash(), tip.slot() + 10L); // block 16 links 15
    assertTrue(window.addBlock(stored(grow.get(0))), "extend the window at the tip");

    try {
      ChainSyncMessage rolled = next.get(10, TimeUnit.SECONDS);
      assertInstanceOf(
          ChainSyncMessage.RollForward.class,
          rolled,
          "an at-tip park rolls forward when the chain grows (not ended)");
    } catch (TimeoutException e) {
      throw new AssertionError("an at-tip park must still roll forward, not hang: " + e, e);
    }
  }
}
