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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** B1/B2: one requested() per range send, rejected() only on MsgNoBlocks, arrival at accept. */
final class BlockFetchClientDetailTest {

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
  void requestedFiresOnceAfterTheRangeSend() throws Exception {
    wire();
    Point from = point(1);
    Point to = point(2);
    CountDownLatch inRequested = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger requested = new AtomicInteger();
    BlockFetchClient client = new BlockFetchClient(clientMux.channel(MiniProtocolId.BLOCK_FETCH));
    client.setFetchObserver(
        new BlockFetchClient.FetchObserver() {
          @Override
          public void requested(Point sentFrom, Point sentTo) {
            assertEquals(from, sentFrom);
            assertEquals(to, sentTo);
            requested.incrementAndGet();
            inRequested.countDown();
            await(release);
          }
        });
    byte[] inner = new byte[] {9, 8, 7};
    byte[] wrapped = wrapped(inner);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread fetch =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    List<byte[]> blocks = client.fetchRange(from, to);
                    assertEquals(1, blocks.size());
                    assertArrayEquals(wrapped, blocks.getFirst());
                  } catch (Throwable t) {
                    failure.set(t);
                    inRequested.countDown();
                  }
                });
    assertTrue(inRequested.await(2, TimeUnit.SECONDS), "requested did not run");
    if (failure.get() != null) {
      throw new AssertionError(failure.get());
    }
    // The request is already on the wire while requested() is still inside its callback.
    BlockFetchRequest request =
        serverMux
            .responderChannel(MiniProtocolId.BLOCK_FETCH)
            .receive(BlockFetch::decodeRequest, 500_000_000L);
    BlockFetchRequest.RequestRange range =
        assertInstanceOf(BlockFetchRequest.RequestRange.class, request);
    assertEquals(from, range.from());
    assertEquals(to, range.to());
    release.countDown();
    MuxChannel server = serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH);
    server.send(BlockFetch.startBatch());
    server.send(BlockFetch.block(inner));
    server.send(BlockFetch.batchDone());
    fetch.join(5_000);
    assertFalse(fetch.isAlive(), "fetchRange did not finish");
    assertEquals(1, requested.get(), "one requested() per MsgRequestRange, not per block");
    if (failure.get() != null) {
      throw new AssertionError(failure.get());
    }
  }

  @Test
  @Timeout(15)
  void bothOverloadsRequestOnceAndNullObserverIsNoop() throws Exception {
    wire();
    AtomicInteger requested = new AtomicInteger();
    BlockFetchClient client = new BlockFetchClient(clientMux.channel(MiniProtocolId.BLOCK_FETCH));
    client.setFetchObserver(
        new BlockFetchClient.FetchObserver() {
          @Override
          public void requested(Point from, Point to) {
            requested.incrementAndGet();
          }
        });
    Thread replies =
        Thread.ofVirtual()
            .start(
                () -> {
                  MuxChannel server = serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH);
                  for (int i = 0; i < 3; i++) {
                    server.receive(BlockFetch::decodeRequest);
                    server.send(BlockFetch.noBlocks());
                  }
                });
    Point from = point(1);
    Point to = point(2);
    assertTrue(client.fetchRange(from, to).isEmpty());
    assertTrue(client.fetchRange(from, to, 3).isEmpty());
    assertEquals(2, requested.get(), "both overloads share the one-send path");
    client.setFetchObserver(null);
    assertTrue(client.fetchRange(from, to).isEmpty());
    replies.join(2_000);
    assertEquals(2, requested.get(), "a null observer is the no-op");
  }

  @Test
  @Timeout(15)
  void rejectedOnlyOnNoBlocksAndArrivalIsTheAcceptInstant() throws Exception {
    wire();
    AtomicInteger rejected = new AtomicInteger();
    BlockFetchClient client = new BlockFetchClient(clientMux.channel(MiniProtocolId.BLOCK_FETCH));
    client.setFetchObserver(
        new BlockFetchClient.FetchObserver() {
          @Override
          public void rejected() {
            rejected.incrementAndGet();
          }
        });
    byte[] first = wrapped(new byte[] {1, 2});
    byte[] second = wrapped(new byte[] {3, 4, 5});
    Thread.ofVirtual()
        .start(
            () -> {
              MuxChannel server = serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH);
              server.receive(BlockFetch::decodeRequest);
              server.send(BlockFetch.noBlocks());
              server.receive(BlockFetch::decodeRequest);
              server.send(BlockFetch.startBatch());
              server.send(BlockFetch.batchDone());
              server.receive(BlockFetch::decodeRequest);
              server.send(BlockFetch.startBatch());
              server.send(BlockFetch.block(new byte[] {1, 2}));
              server.send(BlockFetch.block(new byte[] {3, 4, 5}));
              server.send(BlockFetch.batchDone());
              server.receive(BlockFetch::decodeRequest);
              server.send(BlockFetch.startBatch());
              server.send(BlockFetch.block(new byte[] {1, 2}));
              server.send(BlockFetch.block(new byte[] {3, 4, 5}));
              server.send(BlockFetch.batchDone());
            });
    Point from = point(1);
    Point to = point(2);
    assertTrue(client.fetchRangeDetailed(from, to).isEmpty());
    assertEquals(1, rejected.get(), "MsgNoBlocks rejects the range");
    assertTrue(client.fetchRangeDetailed(from, to, 2).isEmpty());
    assertEquals(1, rejected.get(), "an empty StartBatch/BatchDone is not a rejection");
    Instant before = Instant.now();
    List<FetchedBlock> detailed = client.fetchRangeDetailed(from, to, 2);
    Instant after = Instant.now();
    assertEquals(2, detailed.size());
    assertArrayEquals(first, detailed.get(0).bytes());
    assertArrayEquals(second, detailed.get(1).bytes());
    assertFalse(detailed.get(0).arrivedAt().isBefore(before));
    assertFalse(after.isBefore(detailed.get(1).arrivedAt()));
    assertFalse(detailed.get(1).arrivedAt().isBefore(detailed.get(0).arrivedAt()));
    List<byte[]> plain = client.fetchRange(from, to, 2);
    assertEquals(2, plain.size());
    assertArrayEquals(detailed.get(0).bytes(), plain.get(0));
    assertArrayEquals(detailed.get(1).bytes(), plain.get(1));
  }

  private void wire() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
  }

  private static byte[] wrapped(byte[] inner) {
    return new CborWriter().writeCborInCbor(inner).toByteArray();
  }

  private static Point point(int marker) {
    byte[] hash = new byte[32];
    hash[31] = (byte) marker;
    return Point.at(100L * marker, hash);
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
}
