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
package com.zw3rk.bean.network.protocols.chainsync.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for the LocalChainSync / shared-ChainSync <b>reorg rollback</b> gap surfaced by gap
 * #101's integration test ({@code
 * LocalChainSyncStreamIT.rollsBackToForkPointThenForwardOnNewChain}).
 *
 * <p>When a follower had caught up to our tip and was parked at {@code MsgAwaitReply}, and our
 * chain then <em>reorged past its cursor</em> (a fork dropped the block it was synced to), the
 * {@code ChainSyncResponder} only ever advanced via {@code nextHeader} — which returns empty both
 * at the tip and for an off-chain cursor — so it never sent the {@code MsgRollBackward} the
 * ChainSync contract requires before rolling forward onto the new fork. The parked client hung
 * forever.
 *
 * <p>The fix adds {@link ChainReader#rollbackPoint}: the responder consults it to detect a
 * reorged-away cursor and emits {@code MsgRollBackward} to the common ancestor before resuming.
 * This test drives the shared responder ({@link ChainSyncServer}, the same machine {@code
 * LocalChainSyncServer} wraps) over a real piped mux, forks the chain while the follower is parked
 * at the tip, and asserts a {@code MsgRollBackward} to the fork point followed by a roll forward on
 * the new chain — it hangs to the {@code @Timeout} before the fix.
 */
final class Regression_chainsync_reorg_rollback {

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

  @Test
  @Timeout(20)
  void rollsBackWhenAReorgDropsTheParkedFollowersCursor() throws IOException, InterruptedException {
    ForkableChain chain = new ForkableChain(3); // blocks 0, 1, 2 (tip)

    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Thread.ofVirtual()
        .start(
            new ChainSyncServer(serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC), chain)::run);

    ChainSyncClient client = new ChainSyncClient(clientMux.channel(MiniProtocolId.CHAIN_SYNC));
    assertInstanceOf(
        ChainSyncMessage.IntersectFound.class, client.findIntersect(List.of(Point.ORIGIN)));
    assertInstanceOf(ChainSyncMessage.RollBackward.class, client.requestNext()); // to origin
    assertInstanceOf(ChainSyncMessage.RollForward.class, client.requestNext()); // block 0
    assertInstanceOf(ChainSyncMessage.RollForward.class, client.requestNext()); // block 1
    assertInstanceOf(ChainSyncMessage.RollForward.class, client.requestNext()); // block 2 (tip)

    // At the tip: this requestNext blocks through AwaitReply while the server holds the reply open.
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

    assertTrue(
        chain.reachedTip.await(5, TimeUnit.SECONDS), "server reached the tip and is holding");

    // REORG: drop blocks 2 then extend from block 1 with a different block 2'. The parked
    // follower's
    // cursor (block 2) is no longer on our chain — the server must roll it back to block 1 (the
    // fork
    // point) before rolling forward onto 2'.
    chain.forkAtKeeping(2); // keep blocks 0,1 (indices < 2); drop block 2
    chain.appendForkBlock(); // block 2' on the new chain

    try {
      ChainSyncMessage rolled = next.get(10, TimeUnit.SECONDS); // must NOT hang (the gap)
      ChainSyncMessage.RollBackward back =
          assertInstanceOf(
              ChainSyncMessage.RollBackward.class,
              rolled,
              "a reorg past the parked cursor must roll the follower back, not hang or roll"
                  + " forward");
      assertEquals(100L * 1, back.point().slotNo(), "rolled back to the fork point (block 1)");
    } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
      throw new AssertionError("ChainSync hung on a reorg past the parked cursor (#101): " + e, e);
    }

    // Then roll forward onto the new fork: the next update is block 2' (the fork block).
    ChainSyncMessage forward = client.requestNext();
    ChainSyncMessage.RollForward fwd =
        assertInstanceOf(
            ChainSyncMessage.RollForward.class,
            forward,
            "rolls forward on the new chain after the reorg");
    assertEquals(
        chain.tip().point().slotNo(), fwd.tip().point().slotNo(), "tip is now the fork tip");
  }

  /**
   * An in-memory chain that can both grow and be reorged at runtime, signalling when a reader first
   * reaches its tip — the {@code GrowableChain} of {@code Regression_chainsync_tip_deadlock} plus a
   * fork operation and the {@link ChainReader#rollbackPoint} override the responder consults.
   */
  private static final class ForkableChain implements ChainReader {
    private final List<Point> points = new ArrayList<>();
    private final List<byte[]> headers = new ArrayList<>();
    private int forkSalt; // distinguishes a fork block's hash from the block it replaces
    final CountDownLatch reachedTip = new CountDownLatch(1);

    ForkableChain(int n) {
      for (int i = 0; i < n; i++) {
        add(i, 0);
      }
    }

    /** Truncate to the first {@code keep} blocks (indices {@code 0..keep-1}) — a rollback. */
    synchronized void forkAtKeeping(int keep) {
      while (points.size() > keep) {
        points.remove(points.size() - 1);
        headers.remove(headers.size() - 1);
      }
    }

    /** Append a fork block at the next index, with a distinct (salted) hash. */
    synchronized void appendForkBlock() {
      add(points.size(), ++forkSalt);
    }

    private void add(int i, int salt) {
      byte[] hash = new byte[32];
      hash[31] = (byte) i;
      hash[30] = (byte) salt; // a fork block at index i differs from the original at index i
      points.add(Point.at(100L * i, hash));
      headers.add(new CborWriter().writeBytes(("hdr" + i + "-" + salt).getBytes()).toByteArray());
    }

    @Override
    public synchronized Tip tip() {
      return new Tip(points.get(points.size() - 1), points.size() - 1);
    }

    @Override
    public synchronized Optional<Point> findIntersect(List<Point> candidates) {
      for (Point candidate : candidates) {
        if (candidate.isOrigin()) {
          return Optional.of(Point.ORIGIN);
        }
      }
      return Optional.empty();
    }

    @Override
    public synchronized Optional<ServedHeader> nextHeader(Point cursor) {
      if (cursor.isOrigin()) {
        return points.isEmpty()
            ? Optional.empty()
            : Optional.of(new ServedHeader(points.get(0), headers.get(0)));
      }
      int idx = points.indexOf(cursor);
      if (idx < 0) {
        // The cursor is no longer on our chain (forked away): NO next header — never serve block 0
        // as if from the origin. rollbackPoint handles the rollback; this just must not roll
        // forward.
        return Optional.empty();
      }
      int next = idx + 1;
      if (next >= points.size()) {
        reachedTip.countDown(); // the reader has caught up; the server now holds AwaitReply
        return Optional.empty();
      }
      return Optional.of(new ServedHeader(points.get(next), headers.get(next)));
    }

    @Override
    public synchronized Optional<byte[]> block(Point point) {
      int idx = points.indexOf(point);
      return idx < 0 ? Optional.empty() : Optional.of(headers.get(idx));
    }

    @Override
    public synchronized Optional<Point> rollbackPoint(Point cursor) {
      if (cursor.isOrigin() || points.contains(cursor)) {
        return Optional.empty(); // origin / a still-on-chain cursor needs no rollback
      }
      // The cursor was forked away: roll back to the deepest remaining point older than it.
      Point target = Point.ORIGIN;
      for (Point p : points) {
        if (p.slotNo() < cursor.slotNo()) {
          target = p;
        }
      }
      return Optional.of(target);
    }
  }
}
