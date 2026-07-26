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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end tests for {@link RelayFollower} — the single-upstream follow loop that mirrors a real
 * upstream's chain into a {@link WindowedChainReader} over a real mux. The "upstream" is a {@link
 * RelayServer} serving a {@link RelayChainFixtures} chain (the proven relay-serve path), so these
 * exercise the full pipelined ChainSync → BlockFetch → window path. Covers the Phase-2 gate of
 * {@code lode/plan/light-relay-build-handoff.md}: pipelined fill, rollback propagation, reconnect
 * resume, and the non-archival re-anchor.
 */
final class RelayFollowerTest {

  private static final long MAGIC = 2L; // Preview

  // ---- harness ----------------------------------------------------------------------------------

  /**
   * A test-owned upstream connection: the mux (closed to stop a follower) + the initiator clients.
   */
  private record Conn(Mux mux, ChainSyncClient chainSync, BlockFetchClient blockFetch) {}

  private static Conn connect(int port) {
    Mux mux = Mux.connectTcp("localhost", port, 10_000);
    HandshakeResult handshake =
        HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
    assertInstanceOf(HandshakeResult.Accepted.class, handshake);
    return new Conn(
        mux,
        new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC)),
        new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH)));
  }

  /**
   * Run {@link RelayFollower#syncInto} on a virtual thread; closing {@code conn.mux} stops it. Uses
   * {@code hotWindow = MAX_VALUE} (every block fetched in full) — the producer-follow default.
   */
  private static Thread runSync(Conn conn, WindowedChainReader window, AtomicBoolean running) {
    return runSync(conn, window, running, Integer.MAX_VALUE);
  }

  /** As {@link #runSync(Conn, WindowedChainReader, AtomicBoolean)} with an explicit hot window. */
  private static Thread runSync(
      Conn conn, WindowedChainReader window, AtomicBoolean running, int hotWindowBlocks) {
    return Thread.ofVirtual()
        .start(
            () -> {
              try {
                RelayFollower.syncInto(
                    conn.chainSync(), conn.blockFetch(), window, running::get, hotWindowBlocks);
              } catch (RuntimeException stopped) {
                // the test closed the mux to stop the follower — expected
              }
            });
  }

  private static void stop(AtomicBoolean running, Conn conn, Thread follower)
      throws InterruptedException {
    running.set(false);
    conn.mux().close(); // unblocks syncInto parked in receiveNext at the tip
    follower.join(5_000);
  }

  private static void await(BooleanSupplier condition, long timeoutMillis)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  private static int freePort() throws IOException {
    try (ServerSocket probe = new ServerSocket(0)) {
      return probe.getLocalPort();
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  // ---- pipelined fill (the core gate) -----------------------------------------------------------

  @Test
  @Timeout(30)
  void theWindowTracksAGenesisHoldingUpstreamsTip(@TempDir Path dir) throws Exception {
    int k = 8;
    ChainDb upstreamDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> chain = RelayChainFixtures.chain(k);
    RelayChainFixtures.seed(upstreamDb, chain);
    try (RelayServer upstream = new RelayServer(0, MAGIC, new ChainDbChainReader(upstreamDb))) {
      upstream.start();
      WindowedChainReader window = new WindowedChainReader(100, 100);
      AtomicBoolean running = new AtomicBoolean(true);
      Conn conn = connect(upstream.port());
      Thread follower = runSync(conn, window, running);

      await(() -> window.headerCount() == k, 20_000);

      Blk tip = chain.get(k - 1);
      assertEquals(new Tip(tip.point(), tip.blockNo()), window.tip());
      assertTrue(window.holdsGenesis(), "the upstream holds genesis, so the relay does too");
      assertEquals(
          java.util.Optional.of(Point.ORIGIN), window.findIntersect(List.of(Point.ORIGIN)));
      for (Blk b : chain) {
        assertArrayEquals(
            b.body(), window.block(b.point()).orElseThrow(), "byte-exact body " + b.blockNo());
      }
      stop(running, conn, follower);
    }
    upstreamDb.close();
  }

  // ---- hot window (#32): recent blocks carry full bodies; the cold tail is header-only ----------

  @Test
  @Timeout(30)
  void syncIntoCarriesRecentBodiesAndKeepsTheColdTailHeaderOnly(@TempDir Path dir)
      throws Exception {
    int total = 10; // blocks 0..9, tip = 9
    int hot = 3; // blocks within 3 of the tip (7,8,9) are fetched in full; 0..6 are header-only
    ChainDb upstreamDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> chain = RelayChainFixtures.chain(total);
    RelayChainFixtures.seed(upstreamDb, chain);

    // A spy upstream-refetch over the fixture bodies: records which points were pulled ON DEMAND,
    // so
    // the test can prove the recent bodies were carried by the follow (never pulled), while a
    // cold-tail body is recoverable ONLY via this on-demand hook.
    Map<Point, byte[]> bodies = new HashMap<>();
    for (Blk b : chain) {
      bodies.put(b.point(), b.body());
    }
    List<Point> pulled = new CopyOnWriteArrayList<>();
    WindowedChainReader.BodyFetcher spy =
        p -> {
          pulled.add(p);
          return Optional.ofNullable(bodies.get(p));
        };

    try (RelayServer upstream = new RelayServer(0, MAGIC, new ChainDbChainReader(upstreamDb))) {
      upstream.start();
      WindowedChainReader window = new WindowedChainReader(100, 100, spy);
      AtomicBoolean running = new AtomicBoolean(true);
      Conn conn = connect(upstream.port());
      Thread follower = runSync(conn, window, running, hot);

      await(() -> window.headerCount() == total, 20_000);

      // RECENT (7,8,9) — carried in FULL by the follow: served from cache, the spy never consulted.
      for (int i = total - hot; i < total; i++) {
        Blk b = chain.get(i);
        assertArrayEquals(
            b.body(),
            window.block(b.point()).orElseThrow(),
            "recent body cached (not pulled): block " + b.blockNo());
      }
      assertTrue(pulled.isEmpty(), "recent bodies were carried by the follow — no on-demand fetch");

      // COLD tail (block 0) — header-only: its body is absent from cache and is recovered ONLY by
      // the on-demand fetcher (proving syncInto appended it via addHeader, not a full BlockFetch).
      Blk cold = chain.get(0);
      assertArrayEquals(
          cold.body(), window.block(cold.point()).orElseThrow(), "cold body recovered on demand");
      assertTrue(
          pulled.contains(cold.point()), "the cold-tail body was header-only — pulled on demand");

      stop(running, conn, follower);
    }
    upstreamDb.close();
  }

  // ---- rollback propagation ---------------------------------------------------------------------

  @Test
  @Timeout(30)
  void theWindowFollowsAnUpstreamRollback(@TempDir Path dir) throws Exception {
    ChainDb upstreamDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> base = RelayChainFixtures.chain(6); // 0..5
    RelayChainFixtures.seed(upstreamDb, base);
    try (RelayServer upstream = new RelayServer(0, MAGIC, new ChainDbChainReader(upstreamDb))) {
      upstream.start();
      WindowedChainReader window = new WindowedChainReader(100, 100);
      AtomicBoolean running = new AtomicBoolean(true);
      Conn conn = connect(upstream.port());
      Thread follower = runSync(conn, window, running);
      await(() -> window.headerCount() == 6, 20_000);

      // Upstream reorg: roll back to block 2 and adopt a different fork 3'..6'.
      assertTrue(upstreamDb.rollbackTo(base.get(2).headerHash()));
      List<Blk> fork = RelayChainFixtures.chainFrom(3, 4, base.get(2).headerHash(), 9_999);
      RelayChainFixtures.seed(upstreamDb, fork);
      Blk newTip = fork.get(fork.size() - 1); // block 6'

      await(() -> window.tip().point().equals(newTip.point()), 20_000);

      assertEquals(6L, window.tip().blockNo());
      assertTrue(
          window.findIntersect(List.of(base.get(5).point())).isEmpty(), "old block 5 dropped");
      assertTrue(
          window.findIntersect(List.of(base.get(3).point())).isEmpty(), "old block 3 dropped");
      assertEquals(
          java.util.Optional.of(base.get(2).point()),
          window.findIntersect(List.of(base.get(2).point())),
          "the common ancestor survives");
      assertEquals(
          java.util.Optional.of(newTip.point()), window.findIntersect(List.of(newTip.point())));
      assertArrayEquals(newTip.body(), window.block(newTip.point()).orElseThrow());
      stop(running, conn, follower);
    }
    upstreamDb.close();
  }

  // ---- non-archival upstream: re-anchor at the tip, follow forward ------------------------------

  @Test
  @Timeout(30)
  void aNonArchivalUpstreamReanchorsAtItsTipAndFollowsForward(@TempDir Path dir) throws Exception {
    ChainDb upstreamDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    // A pruned/snapshot upstream: starts at block 5, no genesis (origin intersect refused).
    List<Blk> seedBlocks = RelayChainFixtures.chainFrom(5, 3, filled(32, 0xAB), 500); // 5,6,7
    RelayChainFixtures.seed(upstreamDb, seedBlocks);
    assertFalse(upstreamDb.holdsGenesis());
    try (RelayServer upstream = new RelayServer(0, MAGIC, new ChainDbChainReader(upstreamDb))) {
      upstream.start();
      WindowedChainReader window = new WindowedChainReader(100, 100);
      AtomicBoolean running = new AtomicBoolean(true);
      Conn conn = connect(upstream.port());
      Thread follower = runSync(conn, window, running);

      // The relay cannot intersect at origin; it re-anchors at the upstream's tip (block 7) and
      // follows FORWARD — the anchor block itself is not served (ChainSync only streams forward),
      // so
      // the window starts empty and fills with post-anchor blocks (design edge case 7). Let the
      // relay
      // anchor at block 7 first (otherwise it would anchor at whatever the tip is when it
      // intersects),
      // then produce block 8 and assert the relay follows it.
      await(() -> upstream.activeConnections() >= 1, 10_000);
      Thread.sleep(300); // let the intersect/re-anchor complete and the relay park at block 7
      List<Blk> next = RelayChainFixtures.chainFrom(8, 1, seedBlocks.get(2).headerHash(), 530);
      RelayChainFixtures.seed(upstreamDb, next);
      Blk b8 = next.get(0);

      await(() -> b8.point().equals(window.tip().point()), 20_000);

      assertEquals(8L, window.tip().blockNo());
      assertFalse(window.holdsGenesis(), "the relay mirrors a non-archival upstream — no genesis");
      assertArrayEquals(b8.body(), window.block(b8.point()).orElseThrow());
      assertTrue(
          window.findIntersect(List.of(Point.ORIGIN)).isEmpty(), "ADR-0020: refuse origin-only");
      stop(running, conn, follower);
    }
    upstreamDb.close();
  }

  // ---- reconnect: a fresh connection resumes from the window tip --------------------------------

  @Test
  @Timeout(30)
  void aFreshConnectionResumesFromTheWindowTipAndCatchesUp(@TempDir Path dir) throws Exception {
    ChainDb upstreamDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> first = RelayChainFixtures.chain(5); // 0..4
    RelayChainFixtures.seed(upstreamDb, first);
    try (RelayServer upstream = new RelayServer(0, MAGIC, new ChainDbChainReader(upstreamDb))) {
      upstream.start();
      WindowedChainReader window = new WindowedChainReader(100, 100);

      // Connection 1 catches up to block 4, then drops (mux closed).
      AtomicBoolean running1 = new AtomicBoolean(true);
      Conn conn1 = connect(upstream.port());
      Thread f1 = runSync(conn1, window, running1);
      await(() -> window.headerCount() == 5, 20_000);
      stop(running1, conn1, f1);

      // The upstream grows while the relay is disconnected.
      List<Blk> more =
          RelayChainFixtures.chainFrom(5, 3, first.get(4).headerHash(), 9_000); // 5,6,7
      RelayChainFixtures.seed(upstreamDb, more);

      // Connection 2 (fresh) resumes from the window tip (block 4) and catches up 5..7.
      AtomicBoolean running2 = new AtomicBoolean(true);
      Conn conn2 = connect(upstream.port());
      Thread f2 = runSync(conn2, window, running2);
      Blk newTip = more.get(more.size() - 1); // block 7
      await(() -> newTip.point().equals(window.tip().point()), 20_000);

      assertEquals(8, window.headerCount(), "0..7 after resume");
      assertEquals(7L, window.tip().blockNo());
      stop(running2, conn2, f2);
    }
    upstreamDb.close();
  }

  @Test
  @Timeout(30)
  void aSmallUpstreamReorgWhileDisconnectedIsASmallRollbackNotAFullClear(@TempDir Path dir)
      throws Exception {
    ChainDb upstreamDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> base = RelayChainFixtures.chain(8); // 0..7
    RelayChainFixtures.seed(upstreamDb, base);
    try (RelayServer upstream = new RelayServer(0, MAGIC, new ChainDbChainReader(upstreamDb))) {
      upstream.start();
      WindowedChainReader window = new WindowedChainReader(100, 100);

      // Connection 1 catches the whole 0..7 window, then drops.
      AtomicBoolean running1 = new AtomicBoolean(true);
      Conn conn1 = connect(upstream.port());
      Thread f1 = runSync(conn1, window, running1);
      await(() -> window.headerCount() == 8, 20_000);
      stop(running1, conn1, f1);

      // While disconnected the upstream does a SMALL reorg: roll back to block 5, adopt fork
      // 6'..7'.
      assertTrue(upstreamDb.rollbackTo(base.get(5).headerHash()));
      List<Blk> fork = RelayChainFixtures.chainFrom(6, 2, base.get(5).headerHash(), 9_000); // 6',7'
      RelayChainFixtures.seed(upstreamDb, fork);
      Blk newTip = fork.get(fork.size() - 1); // block 7'

      // Connection 2: the resume LADDER intersects at the still-shared block 5, so the relay does a
      // SMALL rollback (drops the 2 orphaned blocks) instead of clearing the whole window.
      AtomicBoolean running2 = new AtomicBoolean(true);
      Conn conn2 = connect(upstream.port());
      Thread f2 = runSync(conn2, window, running2);
      await(() -> newTip.point().equals(window.tip().point()), 20_000);

      assertEquals(8, window.headerCount(), "0..5,6',7' — the window was not collapsed");
      // The shared prefix survived (NOT a full clear): block 0 is still served.
      assertArrayEquals(base.get(0).body(), window.block(base.get(0).point()).orElseThrow());
      assertEquals(
          java.util.Optional.of(base.get(5).point()),
          window.findIntersect(List.of(base.get(5).point())),
          "the common ancestor (block 5) is retained");
      assertTrue(
          window.findIntersect(List.of(base.get(7).point())).isEmpty(), "old block 7 was dropped");
      assertArrayEquals(newTip.body(), window.block(newTip.point()).orElseThrow());
      stop(running2, conn2, f2);
    }
    upstreamDb.close();
  }

  // ---- follow(): dial + reconnect-on-failure + clean stop --------------------------------------

  @Test
  @Timeout(15)
  void followRetriesAnUnreachableUpstreamAndStopsWhenAsked() throws Exception {
    int deadPort = freePort(); // nothing is listening here
    WindowedChainReader window = new WindowedChainReader(10, 10);
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follower =
        Thread.ofVirtual()
            .start(
                () ->
                    RelayFollower.follow("localhost", deadPort, MAGIC, window, running::get, 100));

    Thread.sleep(500); // several connect-fail / backoff cycles
    assertTrue(follower.isAlive(), "the follower keeps retrying an unreachable upstream");

    running.set(false);
    follower.join(3_000);
    assertFalse(follower.isAlive(), "it stops promptly once running goes false");
    assertEquals(0, window.headerCount(), "nothing followed from an unreachable upstream");
  }

  @Test
  @Timeout(30)
  void followDialsALiveUpstreamAndCatchesUp(@TempDir Path dir) throws Exception {
    int port = freePort();
    ChainDb upstreamDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> chain = RelayChainFixtures.chain(4);
    RelayChainFixtures.seed(upstreamDb, chain);
    WindowedChainReader window = new WindowedChainReader(100, 100);
    AtomicBoolean running = new AtomicBoolean(true);
    Thread follower =
        Thread.ofVirtual()
            .start(() -> RelayFollower.follow("localhost", port, MAGIC, window, running::get, 100));
    try (RelayServer upstream = new RelayServer(port, MAGIC, new ChainDbChainReader(upstreamDb))) {
      upstream.start();
      await(() -> window.headerCount() == 4, 20_000);
      Blk tip = chain.get(3);
      assertEquals(new Tip(tip.point(), tip.blockNo()), window.tip());
      running.set(false);
    }
    // The follower may be parked at the tip; running=false + the closed upstream let its next read
    // time out and return. Best-effort join — a briefly-lingering virtual thread is harmless.
    follower.join(2_000);
    upstreamDb.close();
  }
}
