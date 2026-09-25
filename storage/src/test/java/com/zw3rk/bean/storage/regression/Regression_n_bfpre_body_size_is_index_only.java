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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (N-BFPRE, adversarial review 2026-09-21) — the store half of the BlockFetch preflight
 * fix: <b>a body's size must come from the index, never from a segment read</b>.
 *
 * <p>The responder needs each body's length to charge a batch against its byte budget. Reading the
 * body to measure it turned a ~70-byte {@code MsgRequestRange} into thousands of disk reads for a
 * range it then refused. The settled index already carries {@code bodyLen} per entry; {@link
 * ChainDb#bodySize} hands it over with the same recent-first membership {@link ChainDb#get} has,
 * and without bumping {@link ImmutableDb#bodyReadCount()} — the PERF-6 observability seam.
 */
final class Regression_n_bfpre_body_size_is_index_only {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    h[30] = (byte) (b >> 8);
    return h;
  }

  /** Distinct, non-trivial body lengths so a size can never coincidentally look right. */
  private static byte[] body(int b) {
    byte[] out = new byte[7 + 3 * b];
    out[0] = (byte) b;
    return out;
  }

  private static void fill(ChainDb db) {
    byte[] prev = new byte[0];
    for (int i = 0; i < 10; i++) {
      assertTrue(
          db.addBlock(
              new ChainDb.Block(
                  i, 100L * i, hash(i), prev, new byte[] {(byte) (i + 100)}, body(i))));
      prev = hash(i);
    }
    db.awaitSettled(); // blocks 0..7 settled (k=2 → the fragment holds 8, 9)
  }

  @Test
  void aSettledBodySizeIsAnsweredFromTheIndexWithNoSegmentRead(@TempDir Path dir) {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    ChainDb db = new ChainDb(immutable, 2);
    try {
      fill(db);

      long before = immutable.bodyReadCount();
      OptionalLong size = db.bodySize(hash(3));
      long delta = immutable.bodyReadCount() - before;

      assertTrue(size.isPresent(), "block 3 is settled and held");
      assertEquals(body(3).length, size.getAsLong(), "the index length is the real body length");
      assertEquals(0, delta, "a size probe must read no body — that is the whole point (N-BFPRE)");

      // Non-vacuous: a genuine materialisation of the same block DOES bump the counter, so the
      // zero above is the probe being cheap, not the counter being dead.
      long beforeGet = immutable.bodyReadCount();
      assertTrue(db.get(hash(3)).isPresent());
      assertEquals(
          1,
          immutable.bodyReadCount() - beforeGet,
          "the seam is live: reading the same block materialises it");
    } finally {
      db.close();
    }
  }

  @Test
  void aVolatileBodySizeIsAnsweredFromMemory(@TempDir Path dir) {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    ChainDb db = new ChainDb(immutable, 2);
    try {
      fill(db);

      long before = immutable.bodyReadCount();
      OptionalLong size = db.bodySize(hash(9));
      assertTrue(size.isPresent(), "block 9 is in the volatile fragment");
      assertEquals(body(9).length, size.getAsLong());
      assertEquals(0, immutable.bodyReadCount() - before, "a resident block costs no disk read");
    } finally {
      db.close();
    }
  }

  @Test
  void anUnknownHashProbesEmptyAndStillReadsNothing(@TempDir Path dir) {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    ChainDb db = new ChainDb(immutable, 2);
    try {
      fill(db);

      long before = immutable.bodyReadCount();
      assertFalse(db.bodySize(hash(77)).isPresent(), "a hash we do not hold probes empty");
      assertEquals(0, immutable.bodyReadCount() - before, "and costs no read either");
    } finally {
      db.close();
    }
  }
}
