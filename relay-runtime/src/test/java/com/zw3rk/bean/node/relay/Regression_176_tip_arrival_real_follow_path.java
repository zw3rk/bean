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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for #176 / TW-1c: the relay's {@code [tip-arrival]} emit must fire on the REAL
 * follow-ingest path — {@link RelayFollower#syncInto} &rarr; {@link
 * com.zw3rk.bean.node.follow.N2nFollowEngine} &rarr; the served window — not merely when a
 * test pokes {@code window.addBlock} directly (which {@link WindowedChainReaderArrivalTest} already
 * covers, and which passed while production emitted nothing).
 *
 * <p>Drives a full pipelined ChainSync&rarr;BlockFetch follow of a live {@link RelayServer} into a
 * {@link WindowedChainReader} wired with a capturing arrival sink (exactly as {@code RelayService}
 * wires {@code System.out.println(arrival.logLine())} in production), then asserts the sink
 * RECEIVED one arrival per adopted block.
 */
final class Regression_176_tip_arrival_real_follow_path {

  private static final long MAGIC = 2L; // Preview

  private record Conn(Mux mux, ChainSyncClient chainSync, BlockFetchClient blockFetch) {}

  private static Conn connect(int port) {
    Mux mux = Mux.connectTcp("localhost", port, 10_000);
    HandshakeResult handshake =
        HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
    assertTrue(handshake instanceof HandshakeResult.Accepted);
    return new Conn(
        mux,
        new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC)),
        new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH)));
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

  @Test
  @Timeout(30)
  void theRealPullFollowEmitsOneArrivalPerAdoptedBlock(@TempDir Path dir) throws Exception {
    int k = 8;
    ChainDb upstreamDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> chain = RelayChainFixtures.chain(k);
    RelayChainFixtures.seed(upstreamDb, chain);

    // Capture arrivals exactly as RelayService wires the production sink (println of logLine()),
    // but
    // into a list so the test can assert the emit fired on the follow path.
    List<TipArrival> arrivals = new CopyOnWriteArrayList<>();
    WindowedChainReader window =
        new WindowedChainReader(100, new InMemoryBodyStore(100), null, "preview", arrivals::add);

    try (RelayServer upstream = new RelayServer(0, MAGIC, new ChainDbChainReader(upstreamDb))) {
      upstream.start();
      AtomicBoolean running = new AtomicBoolean(true);
      Conn conn = connect(upstream.port());
      Thread follower =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      // The production ingress follow: full pipelined ChainSync -> BlockFetch ->
                      // window, hot window = MAX_VALUE (every block carried in full via addBlock).
                      RelayFollower.syncInto(
                          conn.chainSync(),
                          conn.blockFetch(),
                          window,
                          running::get,
                          Integer.MAX_VALUE);
                    } catch (RuntimeException stopped) {
                      // the test closes the mux to stop the follower — expected
                    }
                  });

      await(() -> window.headerCount() == k, 20_000);
      // The window adopted all k blocks via the real follow — so the arrival sink must have fired
      // once per adopted block. (Before the fix it fired ZERO times: the emit sat on an overload
      // the
      // follow-ingest never reached.)
      await(() -> arrivals.size() == k, 5_000);

      assertEquals(
          k, arrivals.size(), "one [tip-arrival] per adopted block on the real follow path");
      for (int i = 0; i < k; i++) {
        assertEquals(i, arrivals.get(i).blockNo(), "arrival " + i + " block number");
        assertEquals("preview", arrivals.get(i).net());
        assertEquals("pull", arrivals.get(i).via(), "pull-follow provenance");
      }

      running.set(false);
      conn.mux().close();
      follower.join(5_000);
    }
    upstreamDb.close();
  }

  @Test
  @Timeout(30)
  void theRealEgressFollowEmitsArrivals(@TempDir Path dir) throws Exception {
    int k = 6;
    ChainDb upstreamDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> chain = RelayChainFixtures.chain(k);
    RelayChainFixtures.seed(upstreamDb, chain);

    List<TipArrival> arrivals = new CopyOnWriteArrayList<>();
    WindowedChainReader window =
        new WindowedChainReader(100, new InMemoryBodyStore(100), null, "preview", arrivals::add);

    try (RelayServer upstream = new RelayServer(0, MAGIC, new ChainDbChainReader(upstreamDb))) {
      upstream.start();
      AtomicBoolean running = new AtomicBoolean(true);
      Conn conn = connect(upstream.port());
      Thread follower =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      // The producer-dial-in EGRESS follow (topology-(i) :400x) — the SOURCE feed
                      // of
                      // the whole relay fleet, boundedTipReanchor=true.
                      RelayFollower.syncIntoEgress(
                          conn.chainSync(), conn.blockFetch(), window, running::get);
                    } catch (RuntimeException stopped) {
                      // the test closes the mux to stop the follower — expected
                    }
                  });

      await(() -> window.headerCount() == k, 20_000);
      await(() -> arrivals.size() == k, 5_000);
      assertEquals(k, arrivals.size(), "one [tip-arrival] per adopted block on the egress feed");

      running.set(false);
      conn.mux().close();
      follower.join(5_000);
    }
    upstreamDb.close();
  }

  @Test
  @Timeout(30)
  void theFullRelayServiceEmitsTipArrivalToStdout(@TempDir Path dir) throws Exception {
    int k = 6;
    ChainDb upstreamDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> chain = RelayChainFixtures.chain(k);
    RelayChainFixtures.seed(upstreamDb, chain);

    java.io.PrintStream realOut = System.out;
    java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
    try (RelayServer upstream = new RelayServer(0, MAGIC, new ChainDbChainReader(upstreamDb))) {
      upstream.start();
      // Production construction: the real RelayService (dial mode), disk body store — the deployed
      // shape. RelayService wires arrivalSink = System.out.println(logLine()), so a real follow of
      // this upstream must print one [tip-arrival] line per adopted block to stdout (fly logs).
      RelayService.Config cfg =
          new RelayService.Config(
              MAGIC,
              "localhost",
              upstream.port(),
              0,
              1000,
              1000,
              0,
              100,
              "disk",
              dir.resolve("bodies").toString());
      System.setOut(
          new java.io.PrintStream(captured, true, java.nio.charset.StandardCharsets.UTF_8));
      try (RelayService relay = new RelayService(cfg)) {
        relay.start();
        await(() -> relay.window().headerCount() == k, 20_000);
        // Give the outside-the-lock emits a beat to flush to the captured stdout.
        await(() -> markerCount(captured) >= k, 5_000);
      }
    } finally {
      System.setOut(realOut);
      upstreamDb.close();
    }
    long lines = markerCount(captured);
    assertTrue(lines >= k, "expected >= " + k + " [tip-arrival] stdout lines, saw " + lines);
  }

  /**
   * Count captured stdout lines carrying the {@link TipArrival#MARKER} (no regex — it has {@code
   * [}).
   */
  private static long markerCount(java.io.ByteArrayOutputStream captured) {
    return captured
        .toString(java.nio.charset.StandardCharsets.UTF_8)
        .lines()
        .filter(l -> l.contains(TipArrival.MARKER))
        .count();
  }

  @Test
  @Timeout(40)
  void theRealSwarmFollowEmitsArrivals() throws Exception {
    int k = 6;
    List<Blk> chain = RelayChainFixtures.chain(k);

    // Machine A (ingress source): seeded with the chain, served by its relay fan-out listener.
    WindowedChainReader windowA = new WindowedChainReader(1000, 1000);
    for (Blk b : chain) {
      assertTrue(windowA.addBlock(b.followBlock()), "seed A");
    }
    AtomicBoolean running = new AtomicBoolean(true);
    try (RelayServer relayA = new RelayServer(0, MAGIC, windowA)) {
      relayA.start();
      int aPort = relayA.port();

      // Machine B (swarm follower) with a production-style capturing sink, discovers A and
      // hot-window-follows it via the REAL RelaySwarm -> FollowSession -> N2nFollowEngine path.
      List<TipArrival> arrivals = new CopyOnWriteArrayList<>();
      SwarmPeers peersB = new SwarmPeers("app.internal", Set.of(), name -> List.of("localhost"));
      WindowedChainReader windowB =
          new WindowedChainReader(
              1000, new InMemoryBodyStore(1000), null, "preview", arrivals::add);
      RelaySwarm swarmB = new RelaySwarm(peersB, aPort, MAGIC, windowB, running::get);
      swarmB.start();

      await(() -> windowB.headerCount() == k, 25_000);
      await(() -> arrivals.size() == k, 5_000);
      assertEquals(k, arrivals.size(), "one [tip-arrival] per adopted block on the swarm follow");

      running.set(false);
      swarmB.close();
      windowB.close();
    }
  }
}
