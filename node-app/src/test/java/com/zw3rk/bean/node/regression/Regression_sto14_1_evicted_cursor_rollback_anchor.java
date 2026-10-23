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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * STO14-1: a follower parked on volatile branch A was rolled back to {@code
 * immutable().tipParent()} after a fork switch — but once branch B settles past the fork point, the
 * settled tip sits on a branch the follower never followed. {@link ChainDb} now records an
 * evicted-block rollback anchor at eviction time, and {@link ChainDbChainReader#rollbackPoint}
 * prefers it over the settled tip. Unknown (never-held) hashes keep the settled-tip fallback.
 */
final class Regression_sto14_1_evicted_cursor_rollback_anchor {

  private static byte[] hash(int n) {
    return hashV(n, 0);
  }

  private static byte[] hashV(int n, int variant) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    h[30] = (byte) variant;
    return h;
  }

  private static ChainDb.Block block(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(
        n, 100L * n, hash(n), prev, new byte[] {(byte) (n + 100)}, new byte[] {(byte) n});
  }

  private static ChainDb.Block forkBlock(int n, int variant, byte[] prev) {
    return new ChainDb.Block(
        n, 100L * n, hashV(n, variant), prev, new byte[] {(byte) (n + 200)}, new byte[] {(byte) n});
  }

  private static ChainDb open(java.nio.file.Path dir, int k) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), k);
  }

  @Test
  void evictedCursorRollsBackToTheForkPointNotTheSettledTip(@TempDir java.nio.file.Path dir) {
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i <= 4; i++) {
        db.addBlock(block(i)); // branch A: 0..4
      }
      byte[] forkPoint = hash(2);
      // Branch B is long enough to settle past the fork point (k = 2, tip 6 settles through 4).
      List<ChainDb.Block> branchB =
          List.of(
              forkBlock(3, 1, forkPoint),
              forkBlock(4, 1, hashV(3, 1)),
              forkBlock(5, 1, hashV(4, 1)),
              forkBlock(6, 1, hashV(5, 1)));
      assertTrue(db.switchToFork(forkPoint, branchB));
      db.awaitSettled();

      ChainDbChainReader reader = new ChainDbChainReader(db);

      // (-) a cursor on evicted branch A rolls back to the fork point I, not branch B's tip.
      Optional<Point> rbA3 = reader.rollbackPoint(Point.at(300, hash(3)));
      assertTrue(rbA3.isPresent(), "evicted cursor must roll back");
      assertEquals(200, rbA3.orElseThrow().slotNo());
      assertArrayEquals(forkPoint, rbA3.orElseThrow().hash());
      Optional<Point> rbA4 = reader.rollbackPoint(Point.at(400, hash(4)));
      assertTrue(rbA4.isPresent(), "evicted cursor must roll back");
      assertEquals(200, rbA4.orElseThrow().slotNo());
      assertArrayEquals(forkPoint, rbA4.orElseThrow().hash());

      // (+) a cursor still on chain B needs no rollback.
      assertEquals(Optional.empty(), reader.rollbackPoint(Point.at(600, hashV(6, 1))));
      assertEquals(Optional.empty(), reader.rollbackPoint(Point.at(200, forkPoint)));

      // (+) an unknown never-held hash keeps the settled-tip fallback.
      Optional<Point> rbUnknown = reader.rollbackPoint(Point.at(999, hash(99)));
      assertTrue(rbUnknown.isPresent(), "unknown hash must fall back to the settled tip");
      assertEquals(
          db.immutable().tipParent().orElseThrow().slotNo(), rbUnknown.orElseThrow().slotNo());
      assertArrayEquals(
          db.immutable().tipParent().orElseThrow().hash(), rbUnknown.orElseThrow().hash());
    }
  }

  @Test
  void reappendedBlockForgetsItsEvictionAnchor(@TempDir java.nio.file.Path dir) {
    // A fresh store with nothing settled (k = 100): switching away and back stays volatile, so
    // the re-append path is exercised without the settled store in the way.
    try (ChainDb db = open(dir, 100)) {
      for (int i = 0; i <= 4; i++) {
        db.addBlock(block(i)); // branch A: 0..4
      }
      byte[] forkPoint = hash(2);
      assertTrue(
          db.switchToFork(
              forkPoint, List.of(forkBlock(3, 1, forkPoint), forkBlock(4, 1, hashV(3, 1)))));
      ChainDbChainReader reader = new ChainDbChainReader(db);

      // (-) evicted branch-A cursor rolls back to the fork point.
      Optional<Point> rb = reader.rollbackPoint(Point.at(300, hash(3)));
      assertTrue(rb.isPresent(), "evicted cursor must roll back");
      assertEquals(200, rb.orElseThrow().slotNo());
      assertArrayEquals(forkPoint, rb.orElseThrow().hash());

      // (+) switching back re-appends the evicted blocks: the anchor is forgotten, no rollback.
      assertTrue(
          db.switchToFork(
              forkPoint, List.of(forkBlock(3, 0, forkPoint), forkBlock(4, 0, hash(3)))));
      assertEquals(Optional.empty(), reader.rollbackPoint(Point.at(300, hash(3))));
      assertEquals(Optional.empty(), reader.rollbackPoint(Point.at(400, hash(4))));
    }
  }
}
