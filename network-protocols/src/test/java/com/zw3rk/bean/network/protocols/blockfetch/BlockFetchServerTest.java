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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.ProtocolViolationType;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Drives our {@link BlockFetchServer} with the real {@link BlockFetchClient} over two muxes wired
 * back-to-back: a peer fetches a block range from us as a relay, receiving each block wrapped as
 * {@code #6.24(bytes)} and in order.
 */
final class BlockFetchServerTest {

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

  private BlockFetchClient connect(ChainReader chain) throws IOException {
    startServer(chain, ProtocolViolationLog.shared());
    return new BlockFetchClient(clientMux.channel(MiniProtocolId.BLOCK_FETCH));
  }

  private Thread startServer(ChainReader chain, ProtocolViolationLog violations)
      throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    return Thread.ofVirtual()
        .start(
            new BlockFetchServer(
                    serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH),
                    chain,
                    "peer",
                    violations)
                ::run);
  }

  /** The wrapped on-the-wire form of an inner block, for comparison. */
  private static byte[] wrapped(byte[] inner) {
    return new CborWriter().writeCborInCbor(inner).toByteArray();
  }

  @Test
  @Timeout(15)
  void peerFetchesABlockRange() throws IOException {
    FakeChain chain = new FakeChain(5);
    BlockFetchClient client = connect(chain);

    List<byte[]> fetched = client.fetchRange(chain.point(1), chain.point(3));

    assertEquals(3, fetched.size(), "inclusive range [1,3] is three blocks");
    for (int i = 0; i < 3; i++) {
      assertArrayEquals(
          wrapped(chain.block(i + 1)), fetched.get(i), "block " + (i + 1) + " in order");
    }
  }

  @Test
  @Timeout(15)
  void peerFetchesTheWholeChain() throws IOException {
    FakeChain chain = new FakeChain(4);
    BlockFetchClient client = connect(chain);

    List<byte[]> fetched = client.fetchRange(chain.point(0), chain.point(3));
    assertEquals(4, fetched.size());
    assertArrayEquals(wrapped(chain.block(0)), fetched.get(0));
    assertArrayEquals(wrapped(chain.block(3)), fetched.get(3));
  }

  @Test
  @Timeout(15)
  void reportsNoBlocksForAForeignRange() throws IOException {
    BlockFetchClient client = connect(new FakeChain(3));
    List<byte[]> fetched =
        client.fetchRange(Point.at(999, new byte[] {(byte) 0xAB}), Point.at(1000, new byte[] {1}));
    assertTrue(fetched.isEmpty(), "a range not on our chain yields no blocks");
  }

  @Test
  @Timeout(15)
  void reportsNoBlocksWhenAnInteriorBodyIsMissing() throws IOException {
    FakeChain chain = new FakeChain(5, 2);
    BlockFetchClient client = connect(chain);

    List<byte[]> fetched = client.fetchRange(chain.point(1), chain.point(3));

    assertTrue(
        fetched.isEmpty(), "a successful BlockFetch range must not skip a missing middle body");
  }

  @Test
  void defaultBlockRangeReturnsOnlyCompleteContiguousRanges() {
    FakeChain chain = new FakeChain(4);

    List<byte[]> blocks = chain.blockRange(chain.point(1), chain.point(3));

    assertEquals(3, blocks.size(), "inclusive complete range [1,3] has three blocks");
    assertArrayEquals(chain.block(1), blocks.get(0));
    assertArrayEquals(chain.block(3), blocks.get(2));
  }

  @Test
  void defaultBlockRangeReturnsEmptyWhenAnyBodyIsMissing() {
    FakeChain missingTail = new FakeChain(4, 3);
    FakeChain missingInterior = new FakeChain(4, 2);

    assertTrue(
        missingTail.blockRange(missingTail.point(1), missingTail.point(3)).isEmpty(),
        "default blockRange must not return a sparse range with a missing tail body");
    assertTrue(
        missingInterior.blockRange(missingInterior.point(1), missingInterior.point(3)).isEmpty(),
        "default blockRange must not return a sparse range with a missing interior body");
  }

  @Test
  void preflightDistinguishesCapExceededFromNotOnChain() {
    FakeChain chain = new FakeChain(5);
    var violations = com.zw3rk.bean.network.protocols.ProtocolViolationLog.shared();

    // DIFF-9: a range we HOLD but which exceeds the 1-block cap classifies as CapExceeded — a held-
    // but-too-long range that must be logged distinctly, not conflated with a genuine don't-have.
    BlockFetchServer capped = new BlockFetchServer(null, chain, "peer", violations, 1);
    assertTrue(
        capped.preflight(new BlockFetchRequest.RequestRange(chain.point(1), chain.point(3)))
            instanceof BlockFetchServer.RangePreflight.CapExceeded,
        "a held range over the block cap classifies as CapExceeded");

    BlockFetchServer server = new BlockFetchServer(null, chain, "peer", violations, 4096);

    // A range not on our chain classifies as NotOnChain (a genuine MsgNoBlocks).
    assertTrue(
        server.preflight(
                new BlockFetchRequest.RequestRange(
                    Point.at(999, new byte[] {(byte) 0xAB}), Point.at(1000, new byte[] {1})))
            instanceof BlockFetchServer.RangePreflight.NotOnChain,
        "a range not on our chain classifies as NotOnChain");

    // A held range within caps classifies as Serve with the contiguous inclusive points.
    var served =
        server.preflight(new BlockFetchRequest.RequestRange(chain.point(1), chain.point(3)));
    assertTrue(
        served instanceof BlockFetchServer.RangePreflight.Serve, "a held in-cap range serves");
    assertEquals(
        3,
        ((BlockFetchServer.RangePreflight.Serve) served).points().size(),
        "inclusive range [1,3] preflights to three points");
  }

  @Test
  @Timeout(15)
  void ownerReaderFailureIsNotRecordedAsAPeerViolation() throws Exception {
    FakeChain chain = new FakeChain(2);
    ChainReader failingOwner =
        new ChainReader() {
          @Override
          public Tip tip() {
            return chain.tip();
          }

          @Override
          public Optional<Point> findIntersect(List<Point> candidates) {
            return chain.findIntersect(candidates);
          }

          @Override
          public Optional<ServedHeader> nextHeader(Point cursor) {
            return chain.nextHeader(cursor);
          }

          @Override
          public Optional<byte[]> block(Point point) {
            return chain.block(point);
          }

          @Override
          public Optional<byte[]> peekBlock(Point point) {
            throw new IllegalStateException("owner failed");
          }
        };
    ProtocolViolationLog violations = ProtocolViolationLog.counting(ignored -> {});
    Thread responder = startServer(failingOwner, violations);

    // N-MED-03: an owner-side failure must not be silent — the operator needs a trace of it.
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    PrintStream original = System.err;
    try {
      System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
      clientMux
          .channel(MiniProtocolId.BLOCK_FETCH)
          .send(BlockFetch.requestRange(chain.point(0), chain.point(1)));
      responder.join(2_000);
    } finally {
      System.setErr(original);
    }

    assertTrue(!responder.isAlive());
    assertEquals(0, violations.total());
    String log = captured.toString(StandardCharsets.UTF_8);
    assertTrue(
        log.contains("block-fetch") && log.contains("owner failed"),
        "an owner-side chain-store failure must name itself in the log instead of surfacing to"
            + " the peer as a silent EOF; stderr was: "
            + log);
  }

  @Test
  @Timeout(15)
  void bodyDisappearingAfterPreflightIsALocalReorgNotAPeerViolation() throws Exception {
    FakeChain chain = new FakeChain(2);
    CountDownLatch servingBody = new CountDownLatch(1);
    CountDownLatch rollbackComplete = new CountDownLatch(1);
    AtomicBoolean rolledBack = new AtomicBoolean();
    ChainReader reorging =
        new ChainReader() {
          @Override
          public Tip tip() {
            return chain.tip();
          }

          @Override
          public Optional<Point> findIntersect(List<Point> candidates) {
            return chain.findIntersect(candidates);
          }

          @Override
          public Optional<ServedHeader> nextHeader(Point cursor) {
            return chain.nextHeader(cursor);
          }

          @Override
          public Optional<byte[]> peekBlock(Point point) {
            return chain.block(point); // preflight sees the complete range
          }

          @Override
          public Optional<byte[]> block(Point point) {
            servingBody.countDown(); // serveRange has completed preflight and sent StartBatch
            try {
              if (!rollbackComplete.await(2, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test rollback was not released");
              }
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              throw new IllegalStateException("test interrupted", interrupted);
            }
            return rolledBack.get() ? Optional.empty() : chain.block(point);
          }
        };

    ProtocolViolationLog violations = ProtocolViolationLog.counting(ignored -> {});
    Thread responder = startServer(reorging, violations);

    clientMux
        .channel(MiniProtocolId.BLOCK_FETCH)
        .send(BlockFetch.requestRange(chain.point(0), chain.point(1)));
    assertTrue(servingBody.await(2, TimeUnit.SECONDS), "serve is latched after preflight");
    rolledBack.set(true); // local rollback removes the preflighted body
    rollbackComplete.countDown();
    responder.join(2_000);

    assertTrue(!responder.isAlive(), "the invalidated local batch ends cleanly");
    assertEquals(0, violations.total(), "a local reorg is never charged to the requesting peer");
  }

  /**
   * HC55 (−): the mid-batch body-disappearance race used to end the batch with no log, counter or
   * peer attribution — indistinguishable in ops from a peer violation or a store fault (upstream
   * throws {@code BlockGCed}, consensus {@code BlockFetch/Server.hs:144-146}). It now leaves one
   * WARNING naming the peer and the point, and bumps {@link BlockFetchServer#bodyDisappearedCount}.
   * (+) The wire behaviour and the no-charge verdict are unchanged.
   */
  @Test
  @Timeout(15)
  void bodyDisappearingAfterPreflightIsLoggedAndCounted() throws Exception {
    FakeChain chain = new FakeChain(2);
    AtomicBoolean rolledBack = new AtomicBoolean();
    ChainReader reorging =
        new ChainReader() {
          @Override
          public Tip tip() {
            return chain.tip();
          }

          @Override
          public Optional<Point> findIntersect(List<Point> candidates) {
            return chain.findIntersect(candidates);
          }

          @Override
          public Optional<ServedHeader> nextHeader(Point cursor) {
            return chain.nextHeader(cursor);
          }

          @Override
          public Optional<byte[]> peekBlock(Point point) {
            return chain.block(point); // preflight sees the complete range
          }

          @Override
          public Optional<byte[]> block(Point point) {
            // The first body streams; a rollback removes the second before it is read.
            return rolledBack.getAndSet(true) ? Optional.empty() : chain.block(point);
          }
        };
    ProtocolViolationLog violations = ProtocolViolationLog.counting(ignored -> {});
    long before = BlockFetchServer.bodyDisappearedCount();
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    PrintStream original = System.err;
    Thread responder;
    try {
      System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
      responder = startServer(reorging, violations);
      clientMux
          .channel(MiniProtocolId.BLOCK_FETCH)
          .send(BlockFetch.requestRange(chain.point(0), chain.point(1)));
      responder.join(2_000);
    } finally {
      System.setErr(original);
    }

    assertTrue(!responder.isAlive(), "the invalidated batch still ends the responder");
    assertEquals(0, violations.total(), "still never charged to the requesting peer");
    assertEquals(before + 1, BlockFetchServer.bodyDisappearedCount(), "the race is counted");
    String log = captured.toString(StandardCharsets.UTF_8);
    assertTrue(
        log.contains("block-fetch")
            && log.contains("peer")
            && log.contains(chain.point(1).toString()),
        "the race names the peer and the point; stderr was: " + log);
  }

  @Test
  @Timeout(15)
  void malformedPeerRequestRemainsAChargedProtocolViolation() throws Exception {
    FakeChain chain = new FakeChain(1);
    ProtocolViolationLog violations = ProtocolViolationLog.counting(ignored -> {});
    Thread responder = startServer(chain, violations);

    clientMux
        .channel(MiniProtocolId.BLOCK_FETCH)
        .send(new CborWriter().writeArrayHeader(1).writeUInt(99).toByteArray());
    responder.join(2_000);

    assertTrue(!responder.isAlive());
    assertEquals(1, violations.total());
    assertEquals(1, violations.count(ProtocolViolationType.PROTOCOL_STATE));
  }

  /** A small in-memory chain of {@code n} blocks for the server to serve. */
  private static final class FakeChain implements ChainReader {
    private final List<Point> points = new ArrayList<>();
    private final List<byte[]> blocks = new ArrayList<>();
    private final Set<Integer> missingBodies = new HashSet<>();

    FakeChain(int n, int... missingBodies) {
      for (int missing : missingBodies) {
        this.missingBodies.add(missing);
      }
      for (int i = 0; i < n; i++) {
        byte[] hash = new byte[32];
        hash[31] = (byte) i;
        points.add(Point.at(100L * i, hash));
        blocks.add(new CborWriter().writeBytes(("blk" + i).getBytes()).toByteArray());
      }
    }

    Point point(int i) {
      return points.get(i);
    }

    byte[] block(int i) {
      return blocks.get(i);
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
      return Optional.of(new ServedHeader(points.get(next), blocks.get(next)));
    }

    @Override
    public Optional<byte[]> block(Point point) {
      int idx = points.indexOf(point);
      return idx < 0 || missingBodies.contains(idx)
          ? Optional.empty()
          : Optional.of(blocks.get(idx));
    }
  }
}
