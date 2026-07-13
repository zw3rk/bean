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
package com.zw3rk.bean.storage.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (2026-07-13 deep review, PERF-6): {@code ChainDb.next}/{@code findIntersect} used
 * {@code get(hash)} to learn a block's number, materialising the <em>whole</em> block (body from
 * disk) just to read {@code blockNo()}. Serving one catch-up header cost two full materialisations
 * (parent + successor); every peer (re)connect's find-intersect cost up to 16 full block reads —
 * multiplied by peers on the fan-out.
 *
 * <p>The fix resolves cursors from the in-memory indices ({@code recentByHash} then {@code
 * ImmutableDb.blockNo}, both index-only) and materialises only the successor {@code next} actually
 * returns; {@code findIntersect} compares block numbers from the index and reads no body at all.
 *
 * <p>These tests pin both that the returned points/headers are unchanged (byte-identical) and that
 * the body is not loaded, observed through {@link ImmutableDb#bodyReadCount()} — the same
 * observability seam shape as {@code fsyncCount}.
 */
final class Regression_perf6_cursor_resolution_no_body_read {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    h[30] = (byte) (b >> 8);
    return h;
  }

  private static byte[] header(int b) {
    return new byte[] {(byte) (b + 100), (byte) (b >> 8)};
  }

  private static byte[] body(int b) {
    return new byte[] {(byte) b, (byte) (b + 1), (byte) (b + 2)};
  }

  /** A ChainDb with a settled tail (blocks 0..7 on disk) and a small volatile fragment (8,9). */
  private static void fill(ChainDb db) {
    byte[] prev = new byte[0];
    for (int i = 0; i < 10; i++) {
      assertTrue(db.addBlock(new ChainDb.Block(i, 100L * i, hash(i), prev, header(i), body(i))));
      prev = hash(i);
    }
    db.awaitSettled(); // blocks 0..7 durable in the ImmutableDb (k=2 → recent holds 8,9)
  }

  @Test
  void nextResolvesParentFromIndexAndMaterialisesOnlyTheSuccessor(@TempDir Path dir) {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    ChainDb db = new ChainDb(immutable, 2);
    try {
      fill(db);

      // Parent (block 2) and successor (block 3) are BOTH settled. The old path materialised the
      // parent's body to read its number; the new path reads only the successor from disk.
      long before = immutable.bodyReadCount();
      Optional<StoredBlock> nxt = db.next(hash(2));
      long delta = immutable.bodyReadCount() - before;

      assertTrue(nxt.isPresent(), "block 3 is the successor of block 2");
      assertEquals(3, nxt.orElseThrow().blockNo());
      assertArrayEquals(header(3), nxt.orElseThrow().header(), "successor header byte-exact");
      assertArrayEquals(body(3), nxt.orElseThrow().body(), "successor body byte-exact");
      assertEquals(1, delta, "exactly one body read — the successor, not the parent");
    } finally {
      db.close();
    }
  }

  @Test
  void nextOverAVolatileParentReadsNoDiskBody(@TempDir Path dir) {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    ChainDb db = new ChainDb(immutable, 2);
    try {
      fill(db);

      // Parent (block 8) and successor (block 9) are both in the volatile fragment → the whole
      // resolution is in-memory, zero settled-store body reads.
      long before = immutable.bodyReadCount();
      Optional<StoredBlock> nxt = db.next(hash(8));
      long delta = immutable.bodyReadCount() - before;

      assertTrue(nxt.isPresent());
      assertEquals(9, nxt.orElseThrow().blockNo());
      assertArrayEquals(body(9), nxt.orElseThrow().body());
      assertEquals(0, delta, "volatile parent + volatile successor ⇒ no settled body read");
    } finally {
      db.close();
    }
  }

  @Test
  void findIntersectReadsNoBodyAndReturnsTheHighestCandidate(@TempDir Path dir) {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    ChainDb db = new ChainDb(immutable, 2);
    try {
      fill(db);

      // A realistic (re)connect checkpoint list: several on-chain hashes + one unknown fork hash.
      byte[] unknown = hash(0xBEEF);
      long before = immutable.bodyReadCount();
      Optional<byte[]> intersect =
          db.findIntersect(List.of(hash(1), unknown, hash(6), hash(3), hash(9)));
      long delta = immutable.bodyReadCount() - before;

      assertTrue(intersect.isPresent());
      assertArrayEquals(
          hash(9), intersect.orElseThrow(), "best intersection is the highest on-chain");
      assertEquals(0, delta, "find-intersect resolves from the index — zero body reads");

      // Unknown-only list ⇒ no intersection, still zero body reads.
      long before2 = immutable.bodyReadCount();
      assertTrue(db.findIntersect(List.of(unknown)).isEmpty());
      assertEquals(0, immutable.bodyReadCount() - before2, "no candidate on chain ⇒ no body read");
    } finally {
      db.close();
    }
  }
}
