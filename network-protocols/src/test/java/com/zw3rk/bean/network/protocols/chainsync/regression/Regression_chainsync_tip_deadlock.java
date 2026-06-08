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
 * Regression for codebase-review finding H-3 — ChainSync deadlocked at the tip. When a follower
 * caught up, the server sent {@code MsgAwaitReply} and then looped back to {@code receive}; but in
 * MustReply it holds agency and must <em>send</em> the next roll, while the client is already
 * blocked waiting for it — both wait forever. The server must hold the reply open and roll forward
 * once the chain grows. This is also the project's first writer-while-reader concurrency test.
 */
final class Regression_chainsync_tip_deadlock {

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
  void holdsAtTipThenRollsForwardWhenTheChainGrows() throws IOException, InterruptedException {
    GrowableChain chain = new GrowableChain(2); // blocks 0, 1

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
    assertInstanceOf(ChainSyncMessage.RollForward.class, client.requestNext()); // block 1 (tip)

    // At the tip this requestNext blocks through AwaitReply. Before the fix the server then looped
    // to receive and both sides hung; now it holds the reply and rolls forward when block 2 lands.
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

    assertTrue(chain.reachedTip.await(5, TimeUnit.SECONDS), "server reached the tip and is holding");
    chain.append(); // a new block appears while the follower is waiting

    try {
      ChainSyncMessage rolled = next.get(10, TimeUnit.SECONDS); // must NOT hang (the deadlock)
      assertInstanceOf(ChainSyncMessage.RollForward.class, rolled);
    } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
      throw new AssertionError("ChainSync deadlocked at the tip (H-3): " + e, e);
    }
  }

  /** An in-memory chain that can grow at runtime; signals when a reader first reaches its tip. */
  private static final class GrowableChain implements ChainReader {
    private final List<Point> points = new ArrayList<>();
    private final List<byte[]> headers = new ArrayList<>();
    final CountDownLatch reachedTip = new CountDownLatch(1);

    GrowableChain(int n) {
      for (int i = 0; i < n; i++) {
        add(i);
      }
    }

    synchronized void append() {
      add(points.size());
    }

    private void add(int i) {
      byte[] hash = new byte[32];
      hash[31] = (byte) i;
      points.add(Point.at(100L * i, hash));
      headers.add(new CborWriter().writeBytes(("hdr" + i).getBytes()).toByteArray());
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
      int idx = cursor.isOrigin() ? -1 : points.indexOf(cursor);
      int next = idx + 1;
      if (idx < -1 || next >= points.size()) {
        reachedTip.countDown(); // the reader has caught up; the server now holds AwaitReply
        return Optional.empty();
      }
      return Optional.of(new ServedHeader(points.get(next), headers.get(next)));
    }

    @Override
    public synchronized Optional<byte[]> block(Point point) {
      return Optional.empty();
    }
  }
}
