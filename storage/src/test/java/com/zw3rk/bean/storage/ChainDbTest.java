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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The ChainDB glue: recent blocks live in a volatile, rollback-able fragment; blocks more than
 * {@code k} deep settle into the ImmutableDb. The unified read API (tip / get / next /
 * findIntersect) spans both stores so the relay sees one chain.
 */
final class ChainDbTest {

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
  void extendsAndReportsTip(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      assertTrue(db.tip().isEmpty());
      db.addBlock(block(0));
      db.addBlock(block(1));
      assertEquals(1, db.tip().orElseThrow().blockNo());
      assertEquals(2, db.size());
    }
  }

  @Test
  void rejectsABlockThatDoesNotLinkToTheTip(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      db.addBlock(block(0));
      // a block whose prevHash isn't the current tip is not a valid extension
      ChainDb.Block forked =
          new ChainDb.Block(1, 100, hash(1), hash(99), new byte[] {101}, new byte[] {1});
      assertFalse(db.addBlock(forked), "non-linking block must be rejected");
      assertEquals(0, db.tip().orElseThrow().blockNo());
    }
  }

  @Test
  void settlesBlocksDeeperThanK(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i));
      }
      // k = 2: the last two blocks (3,4) stay volatile; 0,1,2 have settled.
      assertEquals(2, db.immutable().tip().orElseThrow().blockNo());
      assertEquals(5, db.size(), "size spans both stores");
      assertEquals(4, db.tip().orElseThrow().blockNo());
      // a settled block is still readable through the unified view
      assertArrayEquals(hash(0), db.get(hash(0)).orElseThrow().hash());
    }
  }

  @Test
  void readsAndStreamsAcrossTheVolatileImmutableBoundary(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i));
      }
      // next() crosses from the settled chain (2) into the volatile fragment (3)
      assertEquals(0, db.next(null).orElseThrow().blockNo());
      assertEquals(3, db.next(hash(2)).orElseThrow().blockNo());
      assertEquals(4, db.next(hash(3)).orElseThrow().blockNo());
      assertTrue(db.next(hash(4)).isEmpty());
      // findIntersect picks the latest shared hash regardless of which store holds it
      assertArrayEquals(hash(4), db.findIntersect(List.of(hash(1), hash(4))).orElseThrow());
    }
  }

  @Test
  void rollsBackWithinTheVolatileFragment(@TempDir Path dir) {
    try (ChainDb db = open(dir, 3)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i));
      }
      // settled: 0,1 (k=3 keeps 2,3,4 volatile). Roll back to block 2.
      assertTrue(db.rollbackTo(hash(2)));
      assertEquals(2, db.tip().orElseThrow().blockNo());
      assertEquals(3, db.size());
      assertTrue(db.get(hash(3)).isEmpty(), "rolled-back blocks are gone");
      // we can re-extend from the rolled-back tip
      assertTrue(
          db.addBlock(
              new ChainDb.Block(
                  3, 333, hash(33), hash(2), new byte[] {(byte) 133}, new byte[] {33})));
      assertArrayEquals(hash(33), db.tip().orElseThrow().hash());
    }
  }

  @Test
  void refusesToRollBackIntoTheSettledChain(@TempDir Path dir) {
    try (ChainDb db = open(dir, 2)) {
      for (int i = 0; i < 5; i++) {
        db.addBlock(block(i));
      }
      // 0,1,2 settled; rolling back to block 1 would rewrite immutable history.
      assertFalse(db.rollbackTo(hash(1)), "cannot roll back into the settled chain");
      assertEquals(4, db.tip().orElseThrow().blockNo(), "tip unchanged after a refused rollback");
    }
  }
}
