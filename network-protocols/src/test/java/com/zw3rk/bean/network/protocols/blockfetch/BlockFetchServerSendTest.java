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
package com.zw3rk.bean.network.protocols.blockfetch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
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

/** S1/S2/S4: one sendingBlock before each block send, none for NoBlocks, capture stays no-op. */
final class BlockFetchServerSendTest {

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    BlockFetchSendObservers.reset();
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  @Test
  @Timeout(15)
  void callbackIsBeforeTheBlockBytesAndOncePerBlock() throws Exception {
    wire();
    Chain chain = new Chain(1);
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    List<byte[]> hashes = new CopyOnWriteArrayList<>();
    BlockFetchServer server =
        new BlockFetchServer(
            serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH),
            chain,
            "peer",
            ProtocolViolationLog.shared(),
            new BlockFetchServer.SendObserver() {
              @Override
              public void sendingBlock(byte[] blockHash) {
                hashes.add(blockHash == null ? null : blockHash.clone());
                entered.countDown();
                await(release);
              }
            });
    Thread.ofVirtual().start(server::run);
    MuxChannel client = clientMux.channel(MiniProtocolId.BLOCK_FETCH);
    client.send(BlockFetch.requestRange(chain.point(0), chain.point(0)));
    assertInstanceOf(
        BlockFetchMessage.StartBatch.class, client.receive(BlockFetch::decode));
    assertTrue(entered.await(2, TimeUnit.SECONDS), "sendingBlock did not run");
    MuxException timed =
        assertThrows(
            MuxException.class, () -> client.receive(BlockFetch::decode, 100_000_000L));
    assertTrue(timed.getMessage().contains("timed out"), timed.getMessage());
    assertEquals(1, hashes.size());
    assertArrayEquals(chain.point(0).hash(), hashes.getFirst());
    release.countDown();
    assertInstanceOf(BlockFetchMessage.Block.class, client.receive(BlockFetch::decode));
    assertInstanceOf(BlockFetchMessage.BatchDone.class, client.receive(BlockFetch::decode));
  }

  @Test
  @Timeout(15)
  void oneCallbackPerBlockAndNoneForNoBlocksOrCap() throws Exception {
    wire();
    Chain chain = new Chain(3);
    List<byte[]> hashes = new CopyOnWriteArrayList<>();
    BlockFetchServer.SendObserver observer =
        new BlockFetchServer.SendObserver() {
          @Override
          public void sendingBlock(byte[] blockHash) {
            hashes.add(blockHash == null ? null : blockHash.clone());
          }
        };
    Thread.ofVirtual()
        .start(
            new BlockFetchServer(
                    serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH),
                    chain,
                    "peer",
                    ProtocolViolationLog.shared(),
                    observer)
                ::run);
    BlockFetchClient client = new BlockFetchClient(clientMux.channel(MiniProtocolId.BLOCK_FETCH));
    assertEquals(2, client.fetchRange(chain.point(0), chain.point(1)).size());
    assertEquals(2, hashes.size());
    assertArrayEquals(chain.point(0).hash(), hashes.get(0));
    assertArrayEquals(chain.point(1).hash(), hashes.get(1));

    assertTrue(
        client
            .fetchRange(Point.at(9_000, new byte[] {1}), Point.at(9_001, new byte[] {2}))
            .isEmpty());
    assertEquals(2, hashes.size(), "MsgNoBlocks is not a block send");
  }

  @Test
  @Timeout(15)
  void capRefusalDoesNotCallback() throws Exception {
    wire();
    Chain chain = new Chain(3);
    AtomicInteger sends = new AtomicInteger();
    BlockFetchServer server =
        new BlockFetchServer(
            serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH),
            chain,
            "peer",
            ProtocolViolationLog.shared(),
            1);
    server.setSendObserver(
        new BlockFetchServer.SendObserver() {
          @Override
          public void sendingBlock(byte[] blockHash) {
            sends.incrementAndGet();
          }
        });
    Thread.ofVirtual().start(server::run);
    BlockFetchClient client = new BlockFetchClient(clientMux.channel(MiniProtocolId.BLOCK_FETCH));
    assertTrue(client.fetchRange(chain.point(0), chain.point(2)).isEmpty());
    assertEquals(0, sends.get(), "a cap refusal is MsgNoBlocks, not a block send");
  }

  @Test
  void traceHashIsNullForGenesis() {
    assertNull(BlockFetchServer.traceHash(null));
    assertNull(BlockFetchServer.traceHash(Point.ORIGIN));
    assertNull(BlockFetchServer.traceHash(Point.at(1, new byte[0])));
    byte[] hash = new byte[32];
    hash[0] = 7;
    assertArrayEquals(hash, BlockFetchServer.traceHash(Point.at(5, hash)));
  }

  @Test
  @Timeout(15)
  void captureConstructorIgnoresTheInstalledObserver() throws Exception {
    wire();
    AtomicInteger calls = new AtomicInteger();
    BlockFetchSendObservers.install(
        peer -> {
          calls.incrementAndGet();
          throw new IllegalStateException("capture must not consult the holder");
        });
    Chain chain = new Chain(1);
    Thread.ofVirtual()
        .start(
            new BlockFetchServer(
                    serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH), chain)
                ::run);
    List<byte[]> fetched =
        new BlockFetchClient(clientMux.channel(MiniProtocolId.BLOCK_FETCH))
            .fetchRange(chain.point(0), chain.point(0));
    assertEquals(1, fetched.size());
    assertEquals(0, calls.get(), "the two-arg capture constructor does not call forPeer");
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

  private static final class Chain implements ChainReader {
    private final List<Point> points = new ArrayList<>();
    private final List<byte[]> blocks = new ArrayList<>();

    Chain(int n) {
      for (int i = 0; i < n; i++) {
        byte[] hash = new byte[32];
        hash[31] = (byte) (i + 1);
        points.add(Point.at(100L * (i + 1), hash));
        blocks.add(new CborWriter().writeBytes(("blk" + i).getBytes()).toByteArray());
      }
    }

    Point point(int i) {
      return points.get(i);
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
      return Optional.of(new ServedHeader(points.get(next), blocks.get(next)));
    }

    @Override
    public Optional<byte[]> block(Point point) {
      int idx = points.indexOf(point);
      return idx < 0 ? Optional.empty() : Optional.of(blocks.get(idx));
    }
  }
}
