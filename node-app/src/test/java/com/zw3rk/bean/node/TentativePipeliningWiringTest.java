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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.node.relay.TentativeHeaderPipelining;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * P3-A production-boot wiring for P0 tentative-header diffusion pipelining: one shared {@link
 * TentativeHeaderPipelining} per {@link ChainDb} (enabled by default, opt-out via the {@link
 * TentativeHeaderPipelining#ENABLE_PROPERTY kill-switch}) is constructed exactly the way {@code
 * StorageStage} builds it and handed to BOTH the serve-path {@link ChainDbChainReader} and the
 * follower's {@link MultiPeerConfig#tentativePipelining}. Covers the enabled default (shared
 * instance, tentative visible immediately, blocked waiter woken) and the disabled opt-out (null
 * wiring, post-commit-only serve).
 */
final class TentativePipeliningWiringTest {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  private static BlockHeader header(long blockNo, long slot, byte[] prev, byte tag) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        blockNo,
        slot,
        prev,
        new byte[28],
        new byte[32],
        128L,
        hash(200),
        1L,
        9L,
        0L,
        new byte[] {tag, (byte) (tag + 1), (byte) (tag + 2)});
  }

  private static ChainDb.Block stored(BlockHeader h, byte[] body) {
    return new ChainDb.Block(
        h.blockNo(), h.slot(), h.headerHash(), h.prevHash(),
        TentativeHeaderPipelining.ns8HeaderOf(h), body);
  }

  /** A two-block chain (block 0 rooted, block 1 the tip); k keeps everything volatile. */
  private static ChainDb openTip1(Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8);
    db.addBlock(new ChainDb.Block(0, 0, hash(0), new byte[0], new byte[] {100}, new byte[] {0}));
    db.addBlock(
        new ChainDb.Block(1, 100, hash(1), hash(0), new byte[] {101}, new byte[] {1}));
    return db;
  }

  private static Point tipPoint() {
    return Point.at(100, hash(1));
  }

  /** The exact production construction from {@code StorageStage}. */
  private static TentativeHeaderPipelining productionPipelining(ChainDb chainDb) {
    return TentativeHeaderPipelining.isEnabled()
        ? new TentativeHeaderPipelining(chainDb::pokeTipWaiters)
        : null;
  }

  @Test
  void enabledByDefaultConstructsSharedPipeliningAndWakesChainDbWaiters(@TempDir Path dir)
      throws Exception {
    assertTrue(
        TentativeHeaderPipelining.isEnabled(),
        "tentative pipelining defaults to enabled (kill-switch unset)");
    assertTrue(
        TentativeHeaderPipelining.enabled(), "the isEnabled alias agrees with enabled()");
    try (ChainDb db = openTip1(dir)) {
      TentativeHeaderPipelining pipelining = productionPipelining(db);
      assertNotNull(pipelining, "the default boot wires a live pipelining instance");

      // The SAME instance serves peers and receives follower publications.
      ChainDbChainReader reader = new ChainDbChainReader(db, false, null, pipelining);
      MultiPeerConfig config =
          MultiPeerConfig.builder().tentativePipelining(pipelining).build();
      assertSame(
          pipelining,
          config.tentativePipelining().orElseThrow(),
          "the follower config holds the exact shared serve-path instance");

      BlockHeader h2 = header(2, 200, hash(1), (byte) 7);
      byte[] body2 = new byte[] {7, 7, 7, 7};
      Point tentPoint = Point.at(200, h2.headerHash());

      // A downstream peer parked at our tip blocks in awaitNextHeader; the publish must wake it.
      CompletableFuture<Optional<ChainReader.ServedHeader>> waiter =
          CompletableFuture.supplyAsync(() -> reader.awaitNextHeader(tipPoint(), Duration.ofSeconds(30)));
      Thread.sleep(300); // let the waiter park in awaitTipChange so the poke path is exercised

      assertTrue(
          pipelining.maybePublish(h2, body2, db), "contiguous tip extension must publish");
      Optional<ChainReader.ServedHeader> rolled = waiter.get(10, TimeUnit.SECONDS);
      assertTrue(rolled.isPresent(), "the blocked waiter wakes with the tentative header");
      assertEquals(tentPoint, rolled.get().point());
      assertArrayEquals(TentativeHeaderPipelining.ns8HeaderOf(h2), rolled.get().header());
      assertArrayEquals(
          body2, reader.block(tentPoint).orElseThrow(), "the tentative body is servable");

      // The commit serves byte-identical content with no duplicate announce (settle the verdict
      // the way the follower's reconcileTentative does).
      db.addBlock(stored(h2, body2));
      pipelining.reconcile(db);
      assertEquals(tentPoint, reader.nextHeader(tipPoint()).orElseThrow().point());
      assertTrue(
          reader.nextHeader(tentPoint).isEmpty(), "no duplicate RollForward after the commit");
    }
  }

  @Test
  void disabledViaSystemPropertyReturnsNullAndLeavesReaderPostCommitOnly(@TempDir Path dir) {
    String saved = System.getProperty(TentativeHeaderPipelining.ENABLE_PROPERTY);
    System.setProperty(TentativeHeaderPipelining.ENABLE_PROPERTY, "false");
    try (ChainDb db = openTip1(dir)) {
      assertFalse(
          TentativeHeaderPipelining.isEnabled(), "the kill-switch must read live");
      TentativeHeaderPipelining pipelining = productionPipelining(db);
      assertNull(pipelining, "a disabled boot wires no pipelining instance");

      ChainDbChainReader reader = new ChainDbChainReader(db, false, null, pipelining);
      MultiPeerConfig config =
          MultiPeerConfig.builder().tentativePipelining(pipelining).build();
      assertTrue(
          config.tentativePipelining().isEmpty(),
          "a null pipelining normalises to empty (inert pre-P0 serve)");

      // Post-commit serving is untouched by the switch: adoption still diffuses the block.
      BlockHeader h2 = header(2, 200, hash(1), (byte) 7);
      byte[] body2 = new byte[] {7, 7, 7, 7};
      assertTrue(
          reader.nextHeader(tipPoint()).isEmpty(), "nothing is served before the commit");
      db.addBlock(stored(h2, body2));
      Optional<ChainReader.ServedHeader> served = reader.nextHeader(tipPoint());
      assertTrue(served.isPresent(), "post-commit serving works with the switch off");
      assertEquals(Point.at(200, h2.headerHash()), served.get().point());
      assertArrayEquals(body2, reader.block(served.get().point()).orElseThrow());
    } finally {
      if (saved == null) {
        System.clearProperty(TentativeHeaderPipelining.ENABLE_PROPERTY);
      } else {
        System.setProperty(TentativeHeaderPipelining.ENABLE_PROPERTY, saved);
      }
    }
  }
}
