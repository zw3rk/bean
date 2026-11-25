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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchSendObservers;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.localchainsync.LocalChainSyncServer;
import com.zw3rk.bean.network.protocols.relay.ParkedAtTipReader;
import com.zw3rk.bean.node.relay.LoggingChainReader;
import com.zw3rk.bean.observability.trace.LocliTraceEmitter;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Q7: one SendBlock per served block, none for MsgNoBlocks, none from the capture or N2C path.
 * Q8: the N2N wrapper stack keeps blockingRead, and rollback / N2C emit no ServerHeader.
 */
final class LocliN2nTraceTest {

  @AfterEach
  void tearDown() {
    LocliTraceHookup.clearInstalledForTests();
    LocliN2nTrace.reset();
  }

  @Test
  @Timeout(20)
  void oneSendBlockPerBlockAndNoneFromNoBlocksCaptureOrN2c() throws Exception {
    StringBuilder sink = new StringBuilder();
    LocliN2nTrace.install();
    LocliTraceHookup.setInstalledForTests(fixedEmitter(sink));
    FetchChain chain = new FetchChain(2);
    try (Pipes pipes = new Pipes()) {
      Thread.ofVirtual()
          .start(
              new BlockFetchServer(
                      pipes.server.responderChannel(MiniProtocolId.BLOCK_FETCH),
                      chain,
                      "peer-a",
                      ProtocolViolationLog.shared(),
                      BlockFetchSendObservers.forPeer("peer-a"))
                  ::run);
      BlockFetchClient client =
          new BlockFetchClient(pipes.client.channel(MiniProtocolId.BLOCK_FETCH));
      assertEquals(2, client.fetchRange(chain.point(0), chain.point(1)).size());
      List<String> sends = lines(sink, "BlockFetch.Server.SendBlock");
      assertEquals(2, sends.size());
      for (int i = 0; i < 2; i++) {
        String hex = HexFormat.of().formatHex(chain.point(i).hash());
        assertEquals(64, hex.length());
        assertTrue(hex.equals(hex.toLowerCase()));
        String line = sends.get(i);
        assertTrue(line.contains("\"kind\":\"BlockFetchServer\""), line);
        assertTrue(line.contains("\"connectionId\":\"peer-a\""), line);
        assertTrue(line.contains("\"block\":\"" + hex + "\""), line);
        assertFalse(line.contains("@"), line);
        assertFalse(line.contains("risingEdge"), line);
      }
      assertTrue(
          client
              .fetchRange(Point.at(9_000, new byte[] {1}), Point.at(9_001, new byte[] {2}))
              .isEmpty());
      assertEquals(2, lines(sink, "BlockFetch.Server.SendBlock").size());
    }
    try (Pipes pipes = new Pipes()) {
      Thread.ofVirtual()
          .start(
              new BlockFetchServer(pipes.server.responderChannel(MiniProtocolId.BLOCK_FETCH), chain)
                  ::run);
      new BlockFetchClient(pipes.client.channel(MiniProtocolId.BLOCK_FETCH))
          .fetchRange(chain.point(0), chain.point(0));
      assertEquals(
          2,
          lines(sink, "BlockFetch.Server.SendBlock").size(),
          "the capture constructor does not emit SendBlock");
    }
    BlockFetchSendObservers.forPeer("peer-a").sendingBlock(null);
    BlockFetchSendObservers.forPeer("peer-a").sendingBlock(new byte[0]);
    List<String> genesis = lines(sink, "BlockFetch.Server.SendBlock");
    assertEquals(4, genesis.size());
    assertTrue(genesis.get(2).contains("\"block\":\"GenesisHash\""), genesis.get(2));
    assertTrue(genesis.get(3).contains("\"block\":\"GenesisHash\""), genesis.get(3));

    try (Pipes pipes = new Pipes()) {
      PlainChain plain = new PlainChain(1);
      Thread.ofVirtual()
          .start(
              new LocalChainSyncServer(
                      pipes.server.responderChannel(MiniProtocolId.CHAIN_SYNC), plain)
                  ::run);
      ChainSyncClient client =
          new ChainSyncClient(pipes.client.channel(MiniProtocolId.CHAIN_SYNC));
      client.findIntersect(List.of(Point.ORIGIN));
      client.requestNext();
      client.requestNext();
    }
    assertTrue(lines(sink, "ChainSync.ServerHeader.Update").isEmpty(), sink.toString());
    assertEquals(4, lines(sink, "BlockFetch.Server.SendBlock").size(), sink.toString());
  }

  @Test
  @Timeout(20)
  void parkedServeKeepsBlockingReadAndRollbackEmitsNothing() throws Exception {
    StringBuilder sink = new StringBuilder();
    LocliN2nTrace.install();
    LocliTraceHookup.setInstalledForTests(fixedEmitter(sink));
    Scripted scripted = new Scripted();
    ConsumerRegistry registry = new ConsumerRegistry();
    registry.register("peer-1");
    CountDownLatch parked = new CountDownLatch(1);
    ChainReader stack =
        new ParkedAtTipReader(
            new ConsumerTrackingChainReader(
                new LoggingChainReader(scripted, "peer-1", DiffusionObserver.NOOP),
                "peer-1",
                registry),
            parked::countDown,
            () -> {});
    CountDownLatch sawImmediate = new CountDownLatch(1);
    CountDownLatch holdImmediate = new CountDownLatch(1);
    CountDownLatch finished = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    try (Pipes pipes = new Pipes()) {
      Thread.ofVirtual()
          .start(
              new ChainSyncServer(pipes.server.responderChannel(MiniProtocolId.CHAIN_SYNC), stack)
                  ::run);
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  ChainSyncClient client =
                      new ChainSyncClient(pipes.client.channel(MiniProtocolId.CHAIN_SYNC));
                  client.findIntersect(List.of(Point.ORIGIN));
                  assertInstanceOf(
                      ChainSyncMessage.RollBackward.class, client.requestNext());
                  client.requestNext();
                  sawImmediate.countDown();
                  await(holdImmediate);
                  client.requestNext();
                  client.requestNext();
                } catch (Throwable t) {
                  failure.set(t);
                } finally {
                  sawImmediate.countDown();
                  finished.countDown();
                }
              });
      try {
        assertTrue(sawImmediate.await(5, TimeUnit.SECONDS), "immediate header was not served");
        if (failure.get() != null) {
          throw new AssertionError(failure.get());
        }
        List<String> immediate = lines(sink, "ChainSync.ServerHeader.Update");
        assertEquals(2, immediate.size(), "rising edge plus falling-edge twin, got: " + sink);
        String hex0 = HexFormat.of().formatHex(scripted.point(0).hash());
        String hex1 = HexFormat.of().formatHex(scripted.point(1).hash());
        String first = immediate.getFirst();
        assertTrue(first.contains("\"addBlock\":\"" + hex0 + "@100\""), first);
        assertTrue(first.contains("\"blockingRead\":false"), first);
        assertTrue(
            first.contains(
                "\"tip\":{\"block\":\"" + hex1 + "\",\"blockNo\":1,\"slot\":200}"),
            first);
        assertTrue(first.contains("\"risingEdge\":true"), first);
        assertTrue(first.contains("\"connectionId\":\"peer-1\""), first);
        String firstTwin = immediate.get(1);
        assertTrue(firstTwin.contains("\"addBlock\":\"" + hex0 + "@100\""), firstTwin);
        assertFalse(firstTwin.contains("risingEdge"), firstTwin);
        assertFalse(hex0.equals(hex1));
        holdImmediate.countDown();
        assertTrue(parked.await(5, TimeUnit.SECONDS), "peer did not park at the tip");
        for (String line : lines(sink, "ChainSync.ServerHeader.Update")) {
          assertTrue(line.contains("\"blockingRead\":false"), line);
        }
        scripted.published.set(3);
        assertTrue(finished.await(5, TimeUnit.SECONDS), "parked header was not served");
        if (failure.get() != null) {
          throw new AssertionError(failure.get());
        }
        List<String> headers = lines(sink, "ChainSync.ServerHeader.Update");
        assertEquals(6, headers.size(), "three headers, each a rising edge plus twin: " + sink);
        String parkedLine = headers.get(4);
        String hex2 = HexFormat.of().formatHex(scripted.point(2).hash());
        assertTrue(parkedLine.contains("\"blockingRead\":true"), parkedLine);
        assertTrue(parkedLine.contains("\"addBlock\":\"" + hex2 + "@300\""), parkedLine);
        assertTrue(parkedLine.contains("\"risingEdge\":true"), parkedLine);
        assertTrue(parkedLine.contains("\"connectionId\":\"peer-1\""), parkedLine);
        String parkedTwin = headers.get(5);
        assertTrue(parkedTwin.contains("\"addBlock\":\"" + hex2 + "@300\""), parkedTwin);
        assertFalse(parkedTwin.contains("risingEdge"), parkedTwin);
      } finally {
        holdImmediate.countDown();
      }
    }

    sink.setLength(0);
    ChainReader rolling =
        new ParkedAtTipReader(
            new ConsumerTrackingChainReader(
                new LoggingChainReader(
                    new AlwaysRollback(), "peer-1", DiffusionObserver.NOOP),
                "peer-1",
                registry),
            () -> {},
            () -> {});
    try (Pipes pipes = new Pipes()) {
      Thread.ofVirtual()
          .start(
              new ChainSyncServer(
                      pipes.server.responderChannel(MiniProtocolId.CHAIN_SYNC), rolling)
                  ::run);
      ChainSyncClient client =
          new ChainSyncClient(pipes.client.channel(MiniProtocolId.CHAIN_SYNC));
      client.findIntersect(List.of(Point.ORIGIN));
      assertInstanceOf(ChainSyncMessage.RollBackward.class, client.requestNext());
      assertInstanceOf(ChainSyncMessage.RollBackward.class, client.requestNext());
    }
    assertTrue(lines(sink, "ChainSync.ServerHeader.Update").isEmpty(), sink.toString());
  }

  @Test
  void disabledTraceDoesNotReadTheTip() {
    AtomicInteger tips = new AtomicInteger();
    ChainReader chain =
        new ChainReader() {
          @Override
          public Tip tip() {
            tips.incrementAndGet();
            return new Tip(Point.ORIGIN, 0);
          }

          @Override
          public Optional<Point> findIntersect(List<Point> points) {
            return Optional.of(Point.ORIGIN);
          }

          @Override
          public Optional<ServedHeader> nextHeader(Point cursor) {
            return Optional.empty();
          }

          @Override
          public Optional<byte[]> block(Point point) {
            return Optional.empty();
          }
        };
    LocliN2nTrace.install();
    byte[] hash = new byte[32];
    hash[0] = 3;
    new LoggingChainReader(chain, "peer-1", DiffusionObserver.NOOP)
        .onServedForward(Point.at(100, hash), true);
    assertEquals(0, tips.get(), "trace-off must not call tip()");

    StringBuilder sink = new StringBuilder();
    LocliTraceHookup.setInstalledForTests(fixedEmitter(sink));
    new LoggingChainReader(chain, "peer-1", DiffusionObserver.NOOP)
        .onServedForward(Point.at(100, hash), true);
    assertEquals(2, tips.get(), "rising edge plus falling-edge twin each read the tip");
    List<String> updates = lines(sink, "ChainSync.ServerHeader.Update");
    assertEquals(2, updates.size(), "rising edge plus falling-edge twin, got: " + sink);
    String line = updates.getFirst();
    assertTrue(line.contains("\"blockingRead\":true"), line);
    assertTrue(line.contains("\"block\":\"genesis\""), line);
    assertTrue(line.contains("\"addBlock\":\"" + HexFormat.of().formatHex(hash) + "@100\""), line);
    assertTrue(line.contains("\"risingEdge\":true"), line);
    assertTrue(line.contains("\"connectionId\":\"peer-1\""), line);
    String twin = updates.get(1);
    assertFalse(twin.contains("risingEdge"), twin);
    assertFalse(line.contains("GenesisHash"), line);
  }

  private static LocliTraceEmitter fixedEmitter(StringBuilder sink) {
    return new LocliTraceEmitter(
        sink, () -> Instant.parse("2026-11-04T00:00:00Z"), "testhost", () -> "7");
  }

  private static List<String> lines(StringBuilder sink, String namespace) {
    List<String> matched = new ArrayList<>();
    for (String line : sink.toString().split("\n")) {
      if (line.contains("\"ns\":\"" + namespace + "\"")) {
        matched.add(line);
      }
    }
    return matched;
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

  private static final class Pipes implements AutoCloseable {
    final Mux client;
    final Mux server;

    Pipes() throws IOException {
      PipedInputStream clientIn = new PipedInputStream(1 << 16);
      PipedInputStream serverIn = new PipedInputStream(1 << 16);
      client = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
      server = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
      client.start();
      server.start();
    }

    @Override
    public void close() {
      client.close();
      server.close();
    }
  }

  /** Three blocks; {@link #published} hides the tail so the tip can sit ahead of the header. */
  private static final class Scripted implements ChainReader {
    final AtomicInteger published = new AtomicInteger(2);
    private final List<Point> points = new ArrayList<>();
    private final List<byte[]> headers = new ArrayList<>();

    Scripted() {
      for (int i = 0; i < 3; i++) {
        byte[] hash = new byte[32];
        hash[31] = (byte) (i + 1);
        points.add(Point.at(100L * (i + 1), hash));
        headers.add(new byte[] {(byte) i});
      }
    }

    Point point(int i) {
      return points.get(i);
    }

    @Override
    public Tip tip() {
      int n = published.get();
      return new Tip(points.get(n - 1), n - 1);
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
      if (next >= published.get()) {
        return Optional.empty();
      }
      return Optional.of(new ServedHeader(points.get(next), headers.get(next)));
    }

    @Override
    public Optional<byte[]> block(Point point) {
      int idx = points.indexOf(point);
      return idx < 0 ? Optional.empty() : Optional.of(headers.get(idx));
    }
  }

  private static final class AlwaysRollback implements ChainReader {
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
  }

  private static final class FetchChain implements ChainReader {
    private final List<Point> points = new ArrayList<>();
    private final List<byte[]> blocks = new ArrayList<>();

    FetchChain(int n) {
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

  /** A plain reader, not a {@link LoggingChainReader}. This is the N2C shape. */
  private static final class PlainChain implements ChainReader {
    private final Point point;
    private final byte[] body;

    PlainChain(int ignored) {
      byte[] hash = new byte[32];
      hash[31] = 8;
      point = Point.at(100, hash);
      body = new byte[] {1, 2, 3};
    }

    @Override
    public Tip tip() {
      return new Tip(point, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return Optional.of(Point.ORIGIN);
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      if (cursor.isOrigin()) {
        return Optional.of(new ServedHeader(point, body));
      }
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point requested) {
      return point.equals(requested) ? Optional.of(body) : Optional.empty();
    }
  }
}
