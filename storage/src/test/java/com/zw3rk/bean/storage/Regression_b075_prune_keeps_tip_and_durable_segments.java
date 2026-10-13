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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * C31 / P40: {@link ImmutableDb#pruneBelow} must never unlink the segment holding the tip (C31: the
 * tail is an empty segment left by a seal whose record was never written) nor the segment holding
 * the newest forced block (P40: a seal inside an unforced batch moved the tail past it).
 *
 * <p>No Haskell rule governs this: ouroboros-consensus ImmutableDB (cardano-node pin) likewise only
 * removes whole chunks strictly older than what it keeps; this is bean-local storage durability.
 */
final class Regression_b075_prune_keeps_tip_and_durable_segments {

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  private static ImmutableDb db(Path store) {
    return new ImmutableDb(store, new SealPolicy(40, 0, 0)); // one block per segment
  }

  private static Path segment(Path store, int id) {
    return store.resolve(String.format(Locale.ROOT, "seg-%08d.dat", id));
  }

  /** (-) C31: the tip's segment sits under an empty active tail; a high horizon must keep it. */
  @Test
  @Timeout(60)
  void anEmptyTailDoesNotLetThePruneUnlinkTheTipSegment(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb d = db(store)) {
      d.append(0, 0, hash(0), new byte[] {1}, new byte[] {2});
      d.append(1, 100, hash(1), new byte[] {1}, new byte[] {2});
    }
    Files.createFile(segment(store, 2)); // a seal that crashed before its record was written
    try (ImmutableDb d = db(store)) {
      d.pruneBelow(10_000);
      assertEquals(1, d.tip().orElseThrow().blockNo(), "tip survives");
      assertTrue(Files.exists(segment(store, 1)), "the tip segment stays");
    }
    try (ImmutableDb d = db(store)) {
      assertEquals(1, d.tip().orElseThrow().blockNo(), "reopens with the tip");
    }
  }

  /** (-) P40: a seal inside an unforced batch must not let the prune drop the last forced block. */
  @Test
  @Timeout(60)
  void aSealInAnUnforcedBatchKeepsTheDurableSegment(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    try (ImmutableDb d = db(store)) {
      d.append(0, 0, hash(0), new byte[] {1}, new byte[] {2}, true);
      d.append(1, 100, hash(1), new byte[] {1}, new byte[] {2}, false); // seals; unforced
      d.pruneBelow(10_000);
      assertTrue(Files.exists(segment(store, 0)), "the durable segment stays");
      assertEquals(0, d.durableTip().orElseThrow().blockNo());
    }
  }

  /** (+) Whole segments strictly below tip and durable segments are still dropped. */
  @Test
  @Timeout(60)
  void olderSegmentsAreStillPruned(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    try (ImmutableDb d = db(store)) {
      for (int i = 0; i < 5; i++) {
        d.append(i, 100L * i, hash(i), new byte[] {1}, new byte[] {2}, true);
      }
      assertEquals(4, d.pruneBelow(10_000));
      assertEquals(4, d.tip().orElseThrow().blockNo());
      assertEquals(1, d.size());
    }
  }
}
