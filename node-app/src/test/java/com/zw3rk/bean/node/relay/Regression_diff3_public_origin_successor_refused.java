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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * DIFF-3 — {@link ChainDbChainReader#nextHeader} must mirror the {@code findIntersect} origin guard.
 * On a snapshot-bootstrapped / front-pruned (ADR-0020) store that does NOT hold genesis, a strict
 * public / N2C reader that refuses an origin intersect must ALSO refuse to serve its oldest retained
 * block (the Mithril snapshot base) as the block-after-origin: that header's prevHash is unlinkable,
 * so handing it to an origin-cursor peer gives it a broken chain. Only the authenticated
 * relay-follow link ({@code relayBackfill=true}) backfills from origin.
 */
final class Regression_diff3_public_origin_successor_refused {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  private static ChainDb open(Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
  }

  private static void seedNonGenesisChain(ChainDb db) {
    // Rooted at block 10 (no genesis link): 10 settles, 11/12 stay volatile.
    db.addBlock(new ChainDb.Block(10, 1000, hash(10), hash(9), new byte[] {110}, new byte[] {10}));
    db.addBlock(new ChainDb.Block(11, 1100, hash(11), hash(10), new byte[] {111}, new byte[] {11}));
    db.addBlock(new ChainDb.Block(12, 1200, hash(12), hash(11), new byte[] {112}, new byte[] {12}));
  }

  @Test
  void strictReaderRefusesTheSnapshotBaseAsOriginSuccessor(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      seedNonGenesisChain(db);

      // The public / N2C reader (relayBackfill=false) already refuses an origin INTERSECT; it must
      // likewise refuse to serve block 10 as the origin-SUCCESSOR (the DIFF-3 gap).
      ChainDbChainReader strict = new ChainDbChainReader(db);
      assertTrue(
          strict.findIntersect(java.util.List.of(Point.ORIGIN)).isEmpty(),
          "guard precondition: the strict reader refuses an origin intersect");
      assertTrue(
          strict.nextHeader(Point.ORIGIN).isEmpty(),
          "a non-genesis store must not serve its oldest retained block as the origin-successor");
    }
  }

  @Test
  void backfillReaderStillServesTheOriginSuccessor(@TempDir Path dir) {
    try (ChainDb db = open(dir)) {
      seedNonGenesisChain(db);
      // The authenticated relay-follow link is unaffected — it still backfills from origin.
      ChainDbChainReader backfill = new ChainDbChainReader(db, true);
      assertTrue(
          backfill.nextHeader(Point.ORIGIN).isPresent(),
          "the relayBackfill reader still serves a block-after-origin (unchanged)");
    }
  }
}
