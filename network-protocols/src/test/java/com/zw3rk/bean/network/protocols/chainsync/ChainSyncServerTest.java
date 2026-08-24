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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Drives our {@link ChainSyncServer} with the real {@link ChainSyncClient} over two muxes wired
 * back-to-back: the client should find the intersection, be rolled back to it, then receive every
 * header on our chain in order — i.e. a peer syncs from us as a relay.
 */
final class ChainSyncServerTest {

  private Mux clientMux;
  private Mux serverMux;
  private Thread serverThread;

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
  void peerSyncsOurChainFromOrigin() throws IOException, InterruptedException {
    int n = 5;
    InMemoryChain chain = new InMemoryChain(n);

    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    ChainSyncServer server =
        new ChainSyncServer(serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC), chain);
    serverThread = Thread.ofVirtual().start(server::run);

    ChainSyncClient client = new ChainSyncClient(clientMux.channel(MiniProtocolId.CHAIN_SYNC));

    // Find the intersection at origin: the server agrees and reports its tip.
    ChainSyncMessage found = client.findIntersect(List.of(Point.ORIGIN));
    ChainSyncMessage.IntersectFound intersect =
        assertInstanceOf(ChainSyncMessage.IntersectFound.class, found);
    assertTrue(intersect.point().isOrigin());
    assertEquals(n - 1, intersect.tip().blockNo());

    // The first requestNext rolls us back to the intersection point.
    ChainSyncMessage rollback = client.requestNext();
    assertTrue(assertInstanceOf(ChainSyncMessage.RollBackward.class, rollback).point().isOrigin());

    // The next n requests stream every header on our chain, in order.
    for (int i = 0; i < n; i++) {
      ChainSyncMessage update = client.requestNext();
      ChainSyncMessage.RollForward forward =
          assertInstanceOf(ChainSyncMessage.RollForward.class, update);
      assertArrayEquals(
          chain.headers.get(i), forward.header(), "header " + i + " streamed verbatim");
      assertEquals(n - 1, forward.tip().blockNo());
    }

    // Announce hook (#59): onServedForward fired once per RollForward, with each served slot.
    List<Long> expectedSlots = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      expectedSlots.add(100L * i);
    }
    assertEquals(
        expectedSlots, chain.servedForward, "onServedForward fires per RollForward (the announce)");

    // RequestNext hook (#48 consumer observability): fired once per RequestNext — the rollback one
    // plus the n roll-forwards — so the registry sees the consumer's poll cadence, including the
    // initial post-intersect rollback request (which serves no header, so onServedForward misses
    // it).
    assertEquals(n + 1, chain.requestNexts.get(), "onRequestNext fires once per RequestNext");
  }

  @Test
  @Timeout(15)
  void reportsNoIntersectionForAForeignPoint() throws IOException {
    InMemoryChain chain = new InMemoryChain(3);

    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    serverThread =
        Thread.ofVirtual()
            .start(
                new ChainSyncServer(serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC), chain)
                    ::run);
    ChainSyncClient client = new ChainSyncClient(clientMux.channel(MiniProtocolId.CHAIN_SYNC));

    ChainSyncMessage reply = client.findIntersect(List.of(Point.at(999, new byte[] {(byte) 0xAB})));
    ChainSyncMessage.IntersectNotFound notFound =
        assertInstanceOf(ChainSyncMessage.IntersectNotFound.class, reply);
    assertEquals(2, notFound.tip().blockNo());
  }

  @Test
  @Timeout(15)
  void ownerReaderFailureIsNotRecordedAsAPeerViolation() throws Exception {
    ProtocolViolationLog violations = ProtocolViolationLog.counting(ignored -> {});
    ChainReader failingOwner =
        new ChainReader() {
          @Override
          public Tip tip() {
            return new Tip(Point.ORIGIN, 0);
          }

          @Override
          public Optional<Point> findIntersect(List<Point> points) {
            throw new IllegalStateException("owner failed");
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
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    serverThread =
        Thread.ofVirtual()
            .start(
                new ChainSyncServer(
                        serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC),
                        failingOwner,
                        "peer",
                        violations)
                    ::run);

    // N-MED-03: an owner-side failure must not be silent — the operator needs a trace of it.
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    PrintStream original = System.err;
    try {
      System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
      clientMux
          .channel(MiniProtocolId.CHAIN_SYNC)
          .send(ChainSync.findIntersect(List.of(Point.ORIGIN)));
      serverThread.join(2_000);
    } finally {
      System.setErr(original);
    }

    assertTrue(!serverThread.isAlive());
    assertEquals(0, violations.total());
    String log = captured.toString(StandardCharsets.UTF_8);
    assertTrue(
        log.contains("chain-sync") && log.contains("owner failed"),
        "an owner-side chain-store failure must name itself in the log instead of surfacing to"
            + " the peer as a silent EOF; stderr was: "
            + log);
  }

  /** A small in-memory chain of {@code n} blocks for the server to serve. */
  private static final class InMemoryChain implements ChainReader {
    private final List<Point> points = new ArrayList<>();
    private final List<byte[]> headers = new ArrayList<>();
    private final List<byte[]> blocks = new ArrayList<>();
    final List<Long> servedForward = new ArrayList<>(); // announce hook (#59): slots rolled forward
    final java.util.concurrent.atomic.AtomicInteger requestNexts =
        new java.util.concurrent.atomic
            .AtomicInteger(); // consumer-observability (#48): poll cadence

    @Override
    public void onServedForward(Point point) {
      servedForward.add(point.slotNo());
    }

    @Override
    public void onRequestNext() {
      requestNexts.incrementAndGet();
    }

    InMemoryChain(int n) {
      for (int i = 0; i < n; i++) {
        byte[] hash = new byte[32];
        hash[31] = (byte) i;
        points.add(Point.at(100L * i, hash));
        headers.add(new CborWriter().writeBytes(("hdr" + i).getBytes()).toByteArray());
        blocks.add(new CborWriter().writeBytes(("blk" + i).getBytes()).toByteArray());
      }
    }

    @Override
    public Tip tip() {
      return new Tip(points.get(points.size() - 1), points.size() - 1);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> candidates) {
      Point best = null;
      int bestIdx = -1;
      for (Point candidate : candidates) {
        if (candidate.isOrigin() && bestIdx < 0) {
          best = Point.ORIGIN; // origin always intersects, but a real point wins
        }
        int idx = points.indexOf(candidate);
        if (idx > bestIdx) {
          bestIdx = idx;
          best = candidate;
        }
      }
      return Optional.ofNullable(best);
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      int idx = cursor.isOrigin() ? -1 : points.indexOf(cursor);
      int next = idx + 1;
      if (idx < -1 || next >= points.size()) {
        return Optional.empty();
      }
      return Optional.of(new ServedHeader(points.get(next), headers.get(next)));
    }

    @Override
    public Optional<byte[]> block(Point point) {
      int idx = points.indexOf(point);
      return idx < 0 ? Optional.empty() : Optional.of(blocks.get(idx));
    }
  }
}
