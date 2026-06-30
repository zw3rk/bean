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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.node.relay.RelayChainFixtures;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import com.zw3rk.bean.node.relay.RelayFollower;
import com.zw3rk.bean.node.relay.WindowedChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (#33): the fly relays served an <b>EMPTY chain</b> to peers — a ChainSync {@code
 * findIntersect} against a relay's fan-out returned an empty window — even though a snapshot-based
 * producer was connected and serving its chain.
 *
 * <p><b>Root cause.</b> A snapshot-bootstrapped producer does NOT {@link ChainDb#holdsGenesis()
 * hold genesis}, so its (ADR-0020-strict) {@link ChainDbChainReader} answered the relay's origin
 * {@code findIntersect} with {@code IntersectNotFound}. The relay's {@code RelayFollower} then
 * cleared its window and re-anchored at the producer's <em>bare tip</em>, following only FORWARD —
 * so until the producer forged/adopted a NEW block, the window stayed empty (and never backfilled
 * the recent ~k). A 2-second health probe therefore saw {@code relayTipSlot = -1}.
 *
 * <p><b>Fix.</b> On the producer's <em>authenticated</em> relay-follow link only, the producer
 * serves its recent settled chain as the origin-successor ({@code new ChainDbChainReader(db,
 * /*relayBackfill=*\/ true)}), so the relay backfills its window with the recent blocks immediately
 * — without relaxing ADR-0020 for any untrusted public/N2C reader.
 *
 * <p>This drives the real {@link RelayFollower#syncInto} pipeline against a {@link RelayServer}
 * serving a NON-genesis producer {@link ChainDb} (small {@code k} ⇒ a settled immutable tip + a
 * volatile fragment). With the STRICT reader the window stays empty (the bug); with the BACKFILL
 * reader it fills with the recent chain (the fix). The producer never produces a new block, so the
 * fill is purely the backfill — not forward-fill.
 */
final class Regression_33_relay_empty_window_nonarchival_producer {

  private static final long MAGIC = 2L; // Preview

  /** A 32-byte non-empty prev_hash so the producer's first block is NOT a genesis successor. */
  private static byte[] nonGenesisPrev() {
    byte[] p = new byte[32];
    Arrays.fill(p, (byte) 0xAB);
    return p;
  }

  /**
   * A NON-genesis producer rooted at block 100 with {@code count} blocks and a small {@code k}, so
   * the older blocks settle into the immutable store (leaving an immutable tip) and the most recent
   * {@code k} stay in the volatile fragment. {@code holdsGenesis()} is false.
   */
  private static ChainDb nonGenesisProducer(Path dir, int k, int count, List<Blk> outChain) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("up")), k);
    List<Blk> chain = RelayChainFixtures.chainFrom(100, count, nonGenesisPrev(), 5_000);
    RelayChainFixtures.seed(db, chain);
    db.awaitSettled(); // ensure everything past k is durable in the immutable store
    outChain.addAll(chain);
    return db;
  }

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  /**
   * Run the production {@link RelayFollower#follow} loop against {@code port} on a virtual thread.
   */
  private static Thread follow(int port, WindowedChainReader window, AtomicBoolean running) {
    return Thread.ofVirtual()
        .name("test-relay-follow")
        .start(() -> RelayFollower.follow("localhost", port, MAGIC, window, running::get, 200));
  }

  @Test
  @Timeout(30)
  void strictReaderLeavesTheRelayWindowEmptyForANonGenesisProducer(@TempDir Path dir)
      throws Exception {
    List<Blk> chain = new ArrayList<>();
    ChainDb producerDb = nonGenesisProducer(dir, 2, 6, chain); // blocks 100..105
    assertFalse(producerDb.holdsGenesis(), "the producer is snapshot-based — no genesis");
    try (RelayServer producer = new RelayServer(0, MAGIC, new ChainDbChainReader(producerDb))) {
      producer.start();
      WindowedChainReader window = new WindowedChainReader(100, 100);
      AtomicBoolean running = new AtomicBoolean(true);
      Thread follower = follow(producer.port(), window, running);

      // The relay connects, intersects, re-anchors at the producer's tip — and (the bug) leaves its
      // window EMPTY because the producer never serves the recent chain backward from the tip and
      // (in this test) never produces a new block to forward-fill.
      await(() -> producer.activeConnections() >= 1, 10_000);
      Thread.sleep(800); // let the full intersect / re-anchor settle
      assertEquals(0, window.headerCount(), "the strict reader backfills nothing — the bug");

      running.set(false);
      follower.interrupt();
      follower.join(3_000);
    }
    producerDb.close();
  }

  @Test
  @Timeout(30)
  void backfillReaderFillsTheRelayWindowWithTheRecentChain(@TempDir Path dir) throws Exception {
    List<Blk> chain = new ArrayList<>();
    ChainDb producerDb = nonGenesisProducer(dir, 2, 6, chain); // blocks 100..105; tip = 105
    assertFalse(producerDb.holdsGenesis(), "the producer is snapshot-based — no genesis");
    Blk tip = chain.get(chain.size() - 1); // block 105
    // The settled immutable tip is the deepest block the relay backfills from (then it follows the
    // volatile fragment forward): with count=6, k=2 ⇒ 100..103 settle, 104/105 stay volatile, so
    // the backfilled window is [103, 104, 105].
    Blk immutableTip = chain.get(chain.size() - 1 - 2); // block 103

    try (RelayServer producer =
        new RelayServer(0, MAGIC, new ChainDbChainReader(producerDb, /* relayBackfill= */ true))) {
      producer.start();
      WindowedChainReader window = new WindowedChainReader(100, 100);
      AtomicBoolean running = new AtomicBoolean(true);
      Thread follower = follow(producer.port(), window, running);

      // The fix: the relay backfills the recent chain WITHOUT any new block being produced.
      await(() -> tip.point().equals(window.tip().point()), 20_000);

      assertTrue(window.headerCount() > 0, "the backfill reader fills the window");
      assertEquals(tip.blockNo(), window.tip().blockNo(), "window tip == producer tip");
      assertFalse(window.holdsGenesis(), "the relay mirrors a non-archival producer — no genesis");
      // The recent chain is backfilled: the settled immutable tip + the volatile fragment.
      assertTrue(
          window.findIntersect(List.of(immutableTip.point())).isPresent(),
          "the settled immutable tip (block 103) was backfilled");
      assertTrue(
          window.findIntersect(List.of(tip.point())).isPresent(), "the volatile tip is present");
      // ADR-0020 still holds on the served window: it does not claim genesis.
      assertTrue(
          window.findIntersect(List.of(Point.ORIGIN)).isEmpty(),
          "the relay window refuses origin-only (ADR-0020)");

      running.set(false);
      follower.interrupt();
      follower.join(3_000);
    }
    producerDb.close();
  }
}
