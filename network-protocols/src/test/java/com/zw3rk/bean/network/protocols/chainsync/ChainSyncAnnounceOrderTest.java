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
package com.zw3rk.bean.network.protocols.chainsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** N2: onServedForward runs immediately before the roll-forward send. N4: rollback does not. */
final class ChainSyncAnnounceOrderTest {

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
  @Timeout(15)
  void announceBlocksBeforeTheRollForwardIsReadable() throws Exception {
    wire();
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    List<Boolean> flags = new CopyOnWriteArrayList<>();
    ChainReader chain =
        new ForwardChain(1) {
          @Override
          public void onServedForward(Point point, boolean blockingRead) {
            flags.add(blockingRead);
            entered.countDown();
            await(release);
          }
        };
    Thread.ofVirtual()
        .start(
            new ChainSyncServer(serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC), chain)
                ::run);
    MuxChannel client = clientMux.channel(MiniProtocolId.CHAIN_SYNC);
    client.send(ChainSync.findIntersect(List.of(Point.ORIGIN)));
    assertInstanceOf(
        ChainSyncMessage.IntersectFound.class, client.receive(ChainSync::decode));
    client.send(ChainSync.requestNext());
    assertInstanceOf(
        ChainSyncMessage.RollBackward.class, client.receive(ChainSync::decode));
    assertTrue(flags.isEmpty(), "the intersection rollback is not an announce");
    client.send(ChainSync.requestNext());
    assertTrue(entered.await(2, TimeUnit.SECONDS), "onServedForward did not run");
    MuxException timed =
        assertThrows(
            MuxException.class, () -> client.receive(ChainSync::decode, 100_000_000L));
    assertTrue(timed.getMessage().contains("timed out"), timed.getMessage());
    assertEquals(List.of(false), flags, "an immediate nextHeader is not a blocking read");
    release.countDown();
    assertInstanceOf(
        ChainSyncMessage.RollForward.class, client.receive(ChainSync::decode));
  }

  @Test
  @Timeout(15)
  void rollbackPointDoesNotAnnounce() throws Exception {
    wire();
    AtomicInteger announced = new AtomicInteger();
    ChainReader chain =
        new ChainReader() {
          @Override
          public Tip tip() {
            return new Tip(Point.ORIGIN, 0);
          }

          @Override
          public Optional<Point> findIntersect(List<Point> points) {
            return Optional.of(Point.ORIGIN);
          }

          @Override
          public Optional<ServedHeader> nextHeader(Point cursor) {
            byte[] hash = new byte[32];
            hash[0] = 9;
            return Optional.of(new ServedHeader(Point.at(5, hash), new byte[] {1}));
          }

          @Override
          public Optional<Point> rollbackPoint(Point cursor) {
            return Optional.of(Point.ORIGIN);
          }

          @Override
          public Optional<byte[]> block(Point point) {
            return Optional.of(new byte[] {1});
          }

          @Override
          public void onServedForward(Point point, boolean blockingRead) {
            announced.incrementAndGet();
          }
        };
    Thread.ofVirtual()
        .start(
            new ChainSyncServer(serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC), chain)
                ::run);
    MuxChannel client = clientMux.channel(MiniProtocolId.CHAIN_SYNC);
    client.send(ChainSync.findIntersect(List.of(Point.ORIGIN)));
    client.receive(ChainSync::decode);
    client.send(ChainSync.requestNext());
    assertInstanceOf(
        ChainSyncMessage.RollBackward.class, client.receive(ChainSync::decode));
    client.send(ChainSync.requestNext());
    assertInstanceOf(
        ChainSyncMessage.RollBackward.class, client.receive(ChainSync::decode));
    assertEquals(0, announced.get(), "MsgRollBackward does not call onServedForward");
  }

  private void wire() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(5, TimeUnit.SECONDS)) {
        throw new IllegalStateException("latch timed out");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
  }

  private static class ForwardChain implements ChainReader {
    private final List<Point> points = new ArrayList<>();
    private final List<byte[]> headers = new ArrayList<>();

    ForwardChain(int n) {
      for (int i = 0; i < n; i++) {
        byte[] hash = new byte[32];
        hash[31] = (byte) (i + 1);
        points.add(Point.at(100L * (i + 1), hash));
        headers.add(new byte[] {(byte) i});
      }
    }

    @Override
    public Tip tip() {
      return new Tip(points.get(points.size() - 1), points.size() - 1);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> candidates) {
      return Optional.of(Point.ORIGIN);
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      int idx = cursor.isOrigin() ? -1 : points.indexOf(cursor);
      if (idx < 0 && !cursor.isOrigin()) {
        return Optional.empty();
      }
      int next = idx + 1;
      if (next >= points.size()) {
        return Optional.empty();
      }
      return Optional.of(new ServedHeader(points.get(next), headers.get(next)));
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.of(new byte[] {1});
    }
  }
}
