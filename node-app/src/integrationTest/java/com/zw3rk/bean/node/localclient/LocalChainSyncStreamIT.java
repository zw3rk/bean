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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import java.io.IOException;
import java.io.InputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Integration / live test of the Node-to-Client <b>LocalChainSync</b> (mini-protocol id 5)
 * <em>whole-block</em> streaming, driven through the real {@link NodeToClientServer} over a real
 * Unix-domain socket — the path a local follower such as {@code cardano-db-sync} / {@code ogmios}
 * walks (gap #101). The N2N {@code ChainSync} streams headers; N2C LocalChainSync streams the
 * <b>whole block</b>, CBOR-in-CBOR (tag&nbsp;24) wrapped, so this asserts the streamed bytes are
 * <em>byte-exact</em> the stored block (not just the header), across several consecutive blocks,
 * plus rollback, intersect-not-found, and a clean Done — the full state-machine surface the minimal
 * {@link com.zw3rk.bean.network.protocols.localchainsync.LocalChainSyncLoopbackTest} only
 * sketches.
 *
 * <p>The chain source is a small mutable in-memory chain ({@link MutableChain}) seeded with a
 * <b>real Conway block</b> (the era-wrapped {@code [7, conway_block]} fixture), exercised
 * end-to-end through {@code NodeToClientServer}'s handshake + LocalChainSync wiring. Whole-block
 * streaming is block-content-agnostic (the server reads {@code reader.block(point)}, wraps it, and
 * splices it into {@code MsgRollForward}), so reusing the same real block bytes at distinct points
 * faithfully exercises the byte-exact path with realistic ~kB block bytes.
 */
final class LocalChainSyncStreamIT {

  private static final long MAGIC = 42;
  private static final int HANDSHAKE = 0;
  private static final int LOCAL_CHAIN_SYNC = 5;

  /** A real era-wrapped Conway block ({@code [7, conway_block]}), ~864 bytes. */
  private static byte[] realConwayBlock() throws IOException {
    try (InputStream in =
        LocalChainSyncStreamIT.class.getResourceAsStream("/block/preview-conway-block.cbor")) {
      assertTrue(in != null, "preview-conway-block.cbor fixture must be on the test classpath");
      return in.readAllBytes();
    }
  }

  /** The CBOR-in-CBOR (tag 24) wrapping LocalChainSync's RollForward carries on the wire. */
  private static byte[] wrapped(byte[] block) {
    return new CborWriter().writeCborInCbor(block).toByteArray();
  }

  // --- live server + client wiring over a real Unix socket --------------------------------------

  private NodeToClientServer server;
  private SocketChannel clientChannel;
  private Mux clientMux;
  private Path socket;

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (clientChannel != null) {
      try {
        clientChannel.close();
      } catch (IOException ignored) {
        // best-effort
      }
    }
    if (server != null) {
      server.close();
    }
    if (socket != null) {
      try {
        Files.deleteIfExists(socket);
      } catch (IOException ignored) {
        // best-effort
      }
    }
  }

  /**
   * Stand up {@link NodeToClientServer} over {@code reader} on a fresh short Unix-socket path
   * (paths are length-limited to ~104 bytes — avoid a deep temp dir), connect a real client, run
   * the N2C handshake, and return the LocalChainSync channel ready to drive.
   */
  private MuxChannel connectLocalChainSync(ChainReader reader) throws IOException {
    socket = Path.of("/tmp", "cb-lcs-" + System.nanoTime() + ".sock");
    server =
        new NodeToClientServer(
            socket, MAGIC, Mempool.witnessesValid(1 << 20), q -> wrapped(new byte[0]), reader);
    server.start();

    clientChannel = SocketChannel.open(StandardProtocolFamily.UNIX);
    clientChannel.connect(UnixDomainSocketAddress.of(socket));
    clientMux =
        new Mux(
            new StreamBearer(
                Channels.newInputStream(clientChannel), Channels.newOutputStream(clientChannel)));
    clientMux.start();
    NodeToClientHandshake.Result hs =
        NodeToClientHandshake.negotiate(clientMux.channel(HANDSHAKE), MAGIC);
    assertTrue(hs.accepted(), "the node accepts the local client's N2C handshake");
    return clientMux.channel(LOCAL_CHAIN_SYNC);
  }

  /**
   * Receive one ChainSync message with a hard deadline: a blocking {@link MuxChannel#receive} on a
   * socket is <b>not</b> interruptible by JUnit's {@code @Timeout} (which can't kill a thread
   * parked in a native read), so a missing reply would wedge the whole suite, not just fail this
   * test. The watchdog closes the client channel on timeout, which makes the blocking read throw —
   * turning a server that fails to roll forward/backward into a clean test failure within seconds.
   */
  private ChainSyncMessage recv(MuxChannel chan) {
    var settled = new java.util.concurrent.atomic.AtomicBoolean(false);
    Thread watchdog =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    Thread.sleep(15_000);
                  } catch (InterruptedException woken) {
                    return; // received in time
                  }
                  if (settled.compareAndSet(false, true)) {
                    try {
                      clientChannel.close(); // unblock the parked receive
                    } catch (IOException ignored) {
                      // best-effort
                    }
                  }
                });
    try {
      return chan.receive(ChainSync::decode);
    } finally {
      if (settled.compareAndSet(false, true)) {
        watchdog.interrupt();
      }
    }
  }

  // --- tests ------------------------------------------------------------------------------------

  /**
   * Happy path: intersect at origin, get rolled back to it, then stream three consecutive whole
   * blocks forward — each {@code MsgRollForward} payload byte-exact the CBOR-in-CBOR-wrapped stored
   * block, every roll reporting the current chain tip — then receive {@code MsgAwaitReply} at the
   * tip.
   */
  @Test
  @Timeout(60)
  void streamsConsecutiveWholeBlocksByteExactFromOrigin() throws IOException {
    byte[] blk = realConwayBlock();
    Point p1 = Point.at(100, new byte[] {1});
    Point p2 = Point.at(200, new byte[] {2});
    Point p3 = Point.at(300, new byte[] {3});
    MutableChain chain = new MutableChain();
    chain.append(p1, blk);
    chain.append(p2, blk);
    chain.append(p3, blk);

    MuxChannel ch = connectLocalChainSync(chain);

    // Intersect at origin → IntersectFound(origin), tip at p3 (blockNo 3).
    ch.send(ChainSync.findIntersect(List.of(Point.ORIGIN)));
    ChainSyncMessage found = recv(ch);
    ChainSyncMessage.IntersectFound intersect =
        assertInstanceOf(ChainSyncMessage.IntersectFound.class, found);
    assertTrue(intersect.point().isOrigin(), "intersection is the origin we asked for");
    assertEquals(300, intersect.tip().point().slotNo(), "tip point is the chain tip p3");
    assertEquals(3, intersect.tip().blockNo(), "tip blockNo is 3");

    // First requestNext rolls us back to the intersection (origin) before any forward.
    ch.send(ChainSync.requestNext());
    ChainSyncMessage.RollBackward back =
        assertInstanceOf(ChainSyncMessage.RollBackward.class, recv(ch));
    assertTrue(back.point().isOrigin(), "first reply rolls back to the intersection (origin)");

    // Then the three blocks roll forward, each carrying the WHOLE block, byte-exact, CBOR-in-CBOR.
    byte[] expectedWrapped = wrapped(blk);
    for (Point p : List.of(p1, p2, p3)) {
      ch.send(ChainSync.requestNext());
      ChainSyncMessage.RollForward fwd =
          assertInstanceOf(ChainSyncMessage.RollForward.class, recv(ch));
      assertArrayEquals(
          expectedWrapped,
          fwd.header(),
          "RollForward at " + p + " must carry the whole block bytes (CBOR-in-CBOR), byte-exact");
      // It is the whole block, not just a header: the payload contains the full block fixture.
      assertTrue(
          fwd.header().length > blk.length,
          "the wrapped payload is at least the whole block plus the tag-24 wrapper");
      // The RollForward tip field is the chain tip (p3), not the point being served — the chain did
      // not grow during this catch-up, so every roll reports the same tip.
      assertEquals(
          300, fwd.tip().point().slotNo(), "RollForward reports the current chain tip (p3)");
      assertEquals(3, fwd.tip().blockNo(), "tip blockNo is the chain height (3)");
    }

    // At the tip: AwaitReply (the server then holds the reply open; tearDown's close unblocks it).
    ch.send(ChainSync.requestNext());
    assertInstanceOf(ChainSyncMessage.AwaitReply.class, recv(ch));
  }

  /**
   * Regression: cardano-api's {@code getLocalChainTip} sends {@code MsgRequestNext} immediately,
   * without first finding an intersection. A snapshot-bootstrapped node cannot stream from origin;
   * it must still answer this tip probe instead of parking forever at an unservable cursor.
   */
  @Test
  @Timeout(60)
  void initialTipProbeOnNonArchivalReaderRollsBackToCurrentTip() throws IOException {
    Point current = Point.at(900, new byte[] {9});
    ChainReader nonArchival =
        new ChainReader() {
          @Override
          public Tip tip() {
            return new Tip(current, 9);
          }

          @Override
          public Optional<Point> findIntersect(List<Point> points) {
            return Optional.empty();
          }

          @Override
          public Optional<ServedHeader> nextHeader(Point cursor) {
            return Optional.empty();
          }

          @Override
          public Optional<byte[]> block(Point point) {
            return Optional.empty();
          }

          @Override
          public boolean servesCursor(Point cursor) {
            return !cursor.isOrigin() && cursor.equals(current);
          }
        };

    MuxChannel ch = connectLocalChainSync(nonArchival);
    ch.send(ChainSync.requestNext());
    ChainSyncMessage.RollBackward reply =
        assertInstanceOf(ChainSyncMessage.RollBackward.class, recv(ch));
    assertEquals(current, reply.point(), "tip-only probe is positioned at the current tip");
    assertEquals(current, reply.tip().point(), "the response reports that same current tip");
  }

  /** Archival control: an initial request still streams the genuine origin successor. */
  @Test
  @Timeout(60)
  void initialRequestOnGenesisReaderStillRollsForward() throws IOException {
    byte[] block = realConwayBlock();
    Point first = Point.at(100, new byte[] {1});
    MutableChain archival = new MutableChain();
    archival.append(first, block);

    MuxChannel ch = connectLocalChainSync(archival);
    ch.send(ChainSync.requestNext());
    ChainSyncMessage.RollForward reply =
        assertInstanceOf(ChainSyncMessage.RollForward.class, recv(ch));
    assertArrayEquals(wrapped(block), reply.header());
    assertEquals(first, reply.tip().point());
  }

  /**
   * Negative: a {@code MsgFindIntersect} with a point not on our chain answers {@code
   * MsgIntersectNotFound} with the current tip — and the connection survives, so a follow-up
   * intersect at origin then succeeds.
   */
  @Test
  @Timeout(60)
  void intersectNotFoundForUnknownPointThenRecovers() throws IOException {
    byte[] blk = realConwayBlock();
    Point p1 = Point.at(100, new byte[] {1});
    MutableChain chain = new MutableChain();
    chain.append(p1, blk);

    MuxChannel ch = connectLocalChainSync(chain);

    // An unknown point → IntersectNotFound, carrying the real tip.
    Point bogus = Point.at(999_999, new byte[] {(byte) 0xde, (byte) 0xad});
    ch.send(ChainSync.findIntersect(List.of(bogus)));
    ChainSyncMessage.IntersectNotFound nf =
        assertInstanceOf(ChainSyncMessage.IntersectNotFound.class, recv(ch));
    assertEquals(100, nf.tip().point().slotNo(), "IntersectNotFound still reports the chain tip");

    // The connection survives: a subsequent intersect at origin succeeds (the protocol did not
    // die).
    ch.send(ChainSync.findIntersect(List.of(Point.ORIGIN)));
    assertInstanceOf(ChainSyncMessage.IntersectFound.class, recv(ch));
  }

  /**
   * Rollback / fork: the client catches up to the tip and parks at {@code AwaitReply}; the chain
   * source then <b>forks</b> — rolls back to a common point and extends with a different block —
   * and the parked client receives {@code MsgRollBackward} to the fork point, then rolls forward on
   * the new chain (byte-exact whole block again). This is the reorg path a local follower must
   * track.
   */
  @Test
  @Timeout(60)
  void rollsBackToForkPointThenForwardOnNewChain() throws IOException, InterruptedException {
    byte[] blkA = realConwayBlock();
    // A distinct second block payload so the post-fork roll-forward is unambiguously the new block.
    byte[] blkB = new CborWriter().writeArrayHeader(2).writeUInt(7).writeBytes(blkA).toByteArray();
    assertNotEquals(0, java.util.Arrays.compare(blkA, blkB), "the fork block differs from blkA");

    Point p1 = Point.at(100, new byte[] {1});
    Point p2 = Point.at(200, new byte[] {2});
    Point p2b = Point.at(210, new byte[] {(byte) 0x2b}); // the fork's replacement for p2
    MutableChain chain = new MutableChain();
    chain.append(p1, blkA);
    chain.append(p2, blkA);

    MuxChannel ch = connectLocalChainSync(chain);

    // Intersect at p1 (a known point mid-chain), roll back to it.
    ch.send(ChainSync.findIntersect(List.of(p1)));
    ChainSyncMessage.IntersectFound found =
        assertInstanceOf(ChainSyncMessage.IntersectFound.class, recv(ch));
    assertEquals(100, found.point().slotNo(), "intersected at p1");

    ch.send(ChainSync.requestNext());
    ChainSyncMessage.RollBackward toIntersect =
        assertInstanceOf(ChainSyncMessage.RollBackward.class, recv(ch));
    assertEquals(100, toIntersect.point().slotNo(), "rolled back to the intersection p1");

    // Roll forward to p2 (the original chain).
    ch.send(ChainSync.requestNext());
    ChainSyncMessage.RollForward atP2 =
        assertInstanceOf(ChainSyncMessage.RollForward.class, recv(ch));
    assertArrayEquals(wrapped(blkA), atP2.header(), "p2 streams blkA, byte-exact");

    // Now caught up to the tip: the next requestNext blocks at AwaitReply until the chain grows.
    ch.send(ChainSync.requestNext());

    // Wait until the server has actually reached the tip and parked at AwaitReply, so the
    // AwaitReply → RollBackward ordering is deterministic (the fork must not beat the AwaitReply).
    assertTrue(
        chain.reachedTip.await(30, java.util.concurrent.TimeUnit.SECONDS),
        "server reached the tip and is holding the reply open");

    // FORK: roll the chain back to p1 and extend with a different block at p2b. The parked server,
    // which had already sent AwaitReply for the requestNext above, must now first roll the client
    // BACK to p1 (the fork point) before rolling forward on the new chain.
    chain.forkTo(p1);
    chain.append(p2b, blkB);

    // The held reply: AwaitReply first (the server entered MustReply at the tip), then —
    // event-driven once the chain grew — a RollBackward to the fork point.
    assertInstanceOf(ChainSyncMessage.AwaitReply.class, recv(ch));
    ChainSyncMessage.RollBackward forkBack =
        assertInstanceOf(ChainSyncMessage.RollBackward.class, recv(ch));
    assertEquals(
        100, forkBack.point().slotNo(), "rolled back to the fork point p1 after the reorg");

    // Then roll forward on the NEW chain: p2b carries blkB, byte-exact.
    ch.send(ChainSync.requestNext());
    ChainSyncMessage.RollForward atP2b =
        assertInstanceOf(ChainSyncMessage.RollForward.class, recv(ch));
    assertEquals(210, atP2b.tip().point().slotNo(), "tip is now the fork tip p2b");
    assertArrayEquals(wrapped(blkB), atP2b.header(), "p2b streams the new block blkB, byte-exact");
  }

  /** Clean termination: the client sends {@code MsgDone} and the server thread returns quietly. */
  @Test
  @Timeout(60)
  void clientDoneTerminatesCleanly() throws IOException {
    byte[] blk = realConwayBlock();
    Point p1 = Point.at(100, new byte[] {1});
    MutableChain chain = new MutableChain();
    chain.append(p1, blk);

    MuxChannel ch = connectLocalChainSync(chain);
    ch.send(ChainSync.findIntersect(List.of(Point.ORIGIN)));
    assertInstanceOf(ChainSyncMessage.IntersectFound.class, recv(ch));

    // Client done: the server's responder loop returns; closing the mux/socket in tearDown is the
    // only teardown needed. No exception must surface — a successful return is the assertion.
    ch.send(ChainSync.done());
  }

  // --- a small mutable in-memory chain, fork-able mid-stream ------------------------------------

  /**
   * A minimal event-driven {@link ChainReader} over an in-memory list of {@code (point, block)}
   * entries. {@link #append} grows the chain and wakes any parked {@link #awaitNextHeader}; {@link
   * #forkTo} truncates it back to a point (a rollback) — together these drive a reorg the ChainSync
   * responder must serve as RollBackward → RollForward. Thread-safe: the server serves on its own
   * virtual thread while the test mutates the chain.
   */
  private static final class MutableChain implements ChainReader {
    private record Entry(Point point, byte[] block) {}

    // CopyOnWriteArrayList: lock-free reads on the server thread; the test thread mutates.
    private final List<Entry> entries = new CopyOnWriteArrayList<>();
    private final Object growth = new Object(); // monitor for awaitNextHeader wakeups
    // Counts down when a reader first reaches the tip (nextHeader returns empty there) — lets the
    // test fork the chain only AFTER the server has parked at AwaitReply, so the AwaitReply →
    // RollBackward ordering is deterministic (no race between the fork and the AwaitReply send).
    final java.util.concurrent.CountDownLatch reachedTip =
        new java.util.concurrent.CountDownLatch(1);

    void append(Point point, byte[] block) {
      entries.add(new Entry(point, block.clone()));
      synchronized (growth) {
        growth.notifyAll();
      }
    }

    /** Truncate the chain back to (and including) {@code point} — a rollback / fork. */
    void forkTo(Point point) {
      List<Entry> kept = new ArrayList<>();
      for (Entry e : entries) {
        kept.add(e);
        if (e.point().equals(point)) {
          break;
        }
      }
      entries.clear();
      entries.addAll(kept);
      synchronized (growth) {
        growth.notifyAll();
      }
    }

    @Override
    public Tip tip() {
      List<Entry> snap = List.copyOf(entries);
      if (snap.isEmpty()) {
        return new Tip(Point.ORIGIN, 0);
      }
      return new Tip(snap.get(snap.size() - 1).point(), snap.size());
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      // The latest of `points` that is on our chain (origin always matches).
      Point best = points.contains(Point.ORIGIN) ? Point.ORIGIN : null;
      for (Entry e : entries) {
        if (points.contains(e.point())) {
          best = e.point();
        }
      }
      return Optional.ofNullable(best);
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      List<Entry> snap = List.copyOf(entries);
      if (cursor.isOrigin()) {
        return snap.isEmpty()
            ? Optional.empty()
            : Optional.of(new ServedHeader(snap.get(0).point(), new byte[0]));
      }
      for (int i = 0; i < snap.size(); i++) {
        if (snap.get(i).point().equals(cursor)) {
          if (i + 1 < snap.size()) {
            return Optional.of(new ServedHeader(snap.get(i + 1).point(), new byte[0]));
          }
          reachedTip.countDown(); // cursor is the tip — the server now holds AwaitReply
          return Optional.empty();
        }
      }
      // The cursor is no longer on our chain (it was forked away): the responder will roll back via
      // its own state. From this reader's view there is no next header past a vanished cursor.
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      for (Entry e : entries) {
        if (e.point().equals(point)) {
          return Optional.of(e.block().clone());
        }
      }
      return Optional.empty();
    }

    @Override
    public Optional<Point> rollbackPoint(Point cursor) {
      // The cursor is still on our chain (or is the origin) → no rollback needed.
      if (cursor.isOrigin()) {
        return Optional.empty();
      }
      List<Entry> snap = List.copyOf(entries);
      for (Entry e : snap) {
        if (e.point().equals(cursor)) {
          return Optional.empty();
        }
      }
      // The cursor was forked away. Roll back to the deepest current-chain point that is still an
      // ancestor of it (this linear model: the last remaining entry older than the cursor), or the
      // origin if none remains.
      Point target = Point.ORIGIN;
      for (Entry e : snap) {
        if (e.point().slotNo() < cursor.slotNo()) {
          target = e.point();
        }
      }
      return Optional.of(target);
    }

    @Override
    public Optional<ServedHeader> awaitNextHeader(Point cursor, Duration timeout) {
      long deadline = System.nanoTime() + timeout.toNanos();
      synchronized (growth) {
        while (true) {
          Optional<ServedHeader> next = nextHeader(cursor);
          if (next.isPresent()) {
            return next;
          }
          long remaining = deadline - System.nanoTime();
          if (remaining <= 0) {
            return Optional.empty();
          }
          try {
            growth.wait(Math.max(1, remaining / 1_000_000));
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Optional.empty();
          }
        }
      }
    }
  }
}
