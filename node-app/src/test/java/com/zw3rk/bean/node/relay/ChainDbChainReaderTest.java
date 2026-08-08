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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The relay's view of the chain. Focused on the origin-intersect rule (ADR-0013 §4): a
 * snapshot-bootstrapped or front-pruned store does not hold genesis and must decline an origin-only
 * sync (IntersectNotFound), while a caught-up peer offering a recent on-chain point is always
 * served — and a genesis-rooted store still offers the origin.
 */
final class ChainDbChainReaderTest {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  private static ChainDb.Block block(int n) {
    byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
    return new ChainDb.Block(
        n, 100L * n, hash(n), prev, new byte[] {(byte) (n + 100)}, new byte[] {(byte) n});
  }

  private static ChainDb open(Path dir, int k) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), k);
  }

  @Test
  void genesisRootedStoreOffersOrigin(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i)); // rooted at block 0
      }
      ChainDbChainReader reader = new ChainDbChainReader(db);
      Optional<Point> r = reader.findIntersect(List.of(Point.ORIGIN));
      assertTrue(r.isPresent(), "a genesis-rooted store can serve from origin");
      assertTrue(r.get().isOrigin());
    }
  }

  @Test
  void nonGenesisStoreDeclinesAnOriginOnlySync(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      // A snapshot-bootstrapped chain rooted at block 10 (block 10 settles, 11/12 volatile).
      db.addBlock(
          new ChainDb.Block(10, 1000, hash(10), hash(9), new byte[] {110}, new byte[] {10}));
      db.addBlock(
          new ChainDb.Block(11, 1100, hash(11), hash(10), new byte[] {111}, new byte[] {11}));
      db.addBlock(
          new ChainDb.Block(12, 1200, hash(12), hash(11), new byte[] {112}, new byte[] {12}));
      ChainDbChainReader reader = new ChainDbChainReader(db);
      assertTrue(
          reader.findIntersect(List.of(Point.ORIGIN)).isEmpty(),
          "a non-genesis-rooted store must report IntersectNotFound for an origin-only offer");
      assertFalse(
          reader.servesCursor(Point.ORIGIN),
          "the same strict reader must not park ChainSync forever at an unservable origin");
    }
  }

  @Test
  void backfillReaderServesOurRecentChainFromOriginToTheAuthenticatedRelay(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      // A snapshot-bootstrapped chain rooted at block 10 (block 10 settles, 11/12 volatile).
      db.addBlock(
          new ChainDb.Block(10, 1000, hash(10), hash(9), new byte[] {110}, new byte[] {10}));
      db.addBlock(
          new ChainDb.Block(11, 1100, hash(11), hash(10), new byte[] {111}, new byte[] {11}));
      db.addBlock(
          new ChainDb.Block(12, 1200, hash(12), hash(11), new byte[] {112}, new byte[] {12}));
      db.awaitSettled(); // block 10 durable in the immutable store; 11/12 stay volatile

      // ADR-0020-strict (every public / N2C reader): an origin-only sync is still refused.
      assertTrue(
          new ChainDbChainReader(db).findIntersect(List.of(Point.ORIGIN)).isEmpty(),
          "the strict reader still refuses origin (ADR-0020 unchanged)");

      // The BACKFILL reader (served only over our authenticated relay link): origin is accepted and
      // the settled tip (block 10) is the block-after-origin, then the volatile fragment forward.
      ChainDbChainReader backfill = new ChainDbChainReader(db, true);
      Optional<Point> origin = backfill.findIntersect(List.of(Point.ORIGIN));
      assertTrue(origin.isPresent() && origin.get().isOrigin(), "backfill accepts an origin sync");
      assertTrue(backfill.servesCursor(Point.ORIGIN), "backfill can advance an origin cursor");

      Optional<ChainReader.ServedHeader> first = backfill.nextHeader(Point.ORIGIN);
      assertTrue(first.isPresent(), "backfill serves a block-after-origin");
      assertArrayEquals(
          hash(10),
          first.get().point().hash(),
          "origin-successor = the settled immutable tip (10)");
      Optional<ChainReader.ServedHeader> second = backfill.nextHeader(first.get().point());
      assertTrue(second.isPresent());
      assertArrayEquals(
          hash(11),
          second.get().point().hash(),
          "then it walks the volatile fragment forward (11)");
    }
  }

  @Test
  void stillServesACaughtUpPeersRecentPoint(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      // Non-genesis chain, but the peer offers a recent on-chain point alongside origin.
      db.addBlock(
          new ChainDb.Block(10, 1000, hash(10), hash(9), new byte[] {110}, new byte[] {10}));
      db.addBlock(
          new ChainDb.Block(11, 1100, hash(11), hash(10), new byte[] {111}, new byte[] {11}));
      ChainDbChainReader reader = new ChainDbChainReader(db);
      Optional<Point> r = reader.findIntersect(List.of(Point.at(1100, hash(11)), Point.ORIGIN));
      assertTrue(r.isPresent(), "a recent on-chain point is always served");
      assertEquals(1100, r.get().slotNo());
      assertArrayEquals(hash(11), r.get().hash());
    }
  }
}
