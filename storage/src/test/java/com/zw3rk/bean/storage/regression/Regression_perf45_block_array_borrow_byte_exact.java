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
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (2026-07-13 deep review, PERF-4/5): the settled block-copy pipeline re-cloned every
 * block's hash/header/body a second time. {@code Segment.read} allocates fresh arrays from disk,
 * then {@code StoredBlock}'s compact constructor cloned them <em>again</em>; on append, {@code
 * ChainDb.Block} cloned all arrays and {@code addBlock} then built a {@code StoredBlock} that
 * cloned them once more — inside the synchronized announce path. For a ~90 KB body served on every
 * relay read this was the dominant steady young-gen feeder behind the leios GC tail.
 *
 * <p>The fix replaces the redundant copy with a documented <b>owned-array borrow</b>: {@code
 * StoredBlock} borrows arrays the caller exclusively owns (fresh disk reads; a {@code Block}'s
 * already-cloned private arrays), keeping the defensive clone only at true trust boundaries — the
 * {@code ChainDb.Block} public API (a caller may retain/mutate its inputs) and the long-lived heap
 * index hash exposed by {@code ImmutableDb.read}.
 *
 * <p>These tests pin the two guarantees the borrow must never break: <b>byte-exactness</b> (a
 * read-then-serve and an append-then-read return byte-identical bytes) and <b>no aliasing of a
 * caller-visible mutable array</b> (mutating a caller's {@code Block} input, or the heap index,
 * cannot corrupt what the store serves). A future over-aggressive borrow (e.g. dropping the {@code
 * Block} clone, or handing out the index hash raw) fails here.
 */
final class Regression_perf45_block_array_borrow_byte_exact {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    h[30] = (byte) (b >> 8);
    return h;
  }

  /** A body large enough that a redundant clone would matter — and distinctive per block. */
  private static byte[] body(int b) {
    byte[] out = new byte[256];
    Arrays.fill(out, (byte) (b + 1));
    out[0] = (byte) b;
    return out;
  }

  private static byte[] header(int b) {
    return new byte[] {(byte) (b + 100), (byte) (b >> 8), 0x7f};
  }

  @Test
  void settledReadIsByteExactAndHashNotAliasedToHeapIndex(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      db.append(0, 100, hash(0), header(0), body(0));
      db.append(1, 200, hash(1), header(1), body(1));

      StoredBlock got = db.get(hash(1)).orElseThrow();
      assertArrayEquals(hash(1), got.hash(), "hash byte-exact");
      assertArrayEquals(header(1), got.header(), "header byte-exact");
      assertArrayEquals(body(1), got.body(), "body byte-exact");

      // The read path clones the long-lived heap-index hash, so two independent reads never share
      // (and thus can never alias) the index's array — a raw hand-out of Entry.hash() would fail.
      StoredBlock again = db.get(hash(1)).orElseThrow();
      assertNotSame(
          got.hash(), again.hash(), "each read owns an independent hash (index not aliased)");
    }
  }

  @Test
  void chainDbAppendThenReadIsByteExactAndDoesNotAliasCallerInput(@TempDir Path dir) {
    // ChainDb owns immutable's close (db.close() → immutable.close()); no try-with-resources on it.
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    ChainDb db = new ChainDb(immutable, 4);
    try {
      // Build a Block from arrays the caller still holds and WILL mutate after handoff.
      byte[] callerHash = hash(0);
      byte[] callerPrev = new byte[0];
      byte[] callerHeader = header(0);
      byte[] callerBody = body(0);
      assertTrue(
          db.addBlock(new ChainDb.Block(0, 100, callerHash, callerPrev, callerHeader, callerBody)),
          "first block extends the empty chain");

      // Mutate every caller array AFTER addBlock — the Block trust boundary cloned them, so the
      // borrow into the StoredBlock never exposes a caller-mutable array.
      Arrays.fill(callerHash, (byte) 0x99);
      Arrays.fill(callerHeader, (byte) 0x99);
      Arrays.fill(callerBody, (byte) 0x99);

      StoredBlock got = db.get(hash(0)).orElseThrow();
      assertArrayEquals(hash(0), got.hash(), "hash unaffected by caller mutation (volatile read)");
      assertArrayEquals(header(0), got.header(), "header unaffected by caller mutation");
      assertArrayEquals(body(0), got.body(), "body unaffected by caller mutation");
      assertArrayEquals(body(0), db.atNumber(0).orElseThrow().body(), "atNumber byte-exact");
    } finally {
      db.close();
    }
  }

  @Test
  void settledPathByteExactAfterAsyncSettle(@TempDir Path dir) {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    ChainDb db = new ChainDb(immutable, 2); // k=2 → blocks 0..N-3 settle to disk
    try {
      byte[] prev = new byte[0];
      for (int i = 0; i < 8; i++) {
        assertTrue(
            db.addBlock(new ChainDb.Block(i, 100L * i, hash(i), prev, header(i), body(i))),
            "block " + i + " extends");
        prev = hash(i);
      }
      db.awaitSettled();
      // Block 0 is well past k → served from the settled ImmutableDb; must be byte-identical.
      Optional<StoredBlock> settled = db.get(hash(0));
      assertTrue(settled.isPresent(), "block 0 settled");
      assertArrayEquals(body(0), settled.orElseThrow().body(), "settled body byte-exact");
      assertArrayEquals(header(0), settled.orElseThrow().header(), "settled header byte-exact");
    } finally {
      db.close();
    }
  }
}
