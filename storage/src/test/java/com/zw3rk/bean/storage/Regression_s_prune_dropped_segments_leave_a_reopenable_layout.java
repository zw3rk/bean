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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * S-PRUNE (2026-09-18 review, Medium): a prune must never leave a segment layout the next open
 * refuses.
 *
 * <p>{@link ImmutableDb}'s open requires consecutive segment ids ({@code discontinuous immutable
 * segment ids}), and it is right to: a hole in the middle of the settled chain is corruption. But
 * the prune itself could make one. Two paths:
 *
 * <ul>
 *   <li><b>Drain timeout.</b> {@code dropSegment} left a pruned segment's FILE on disk when a read
 *       was wedged past the drain bound (LOWLVL-12), then went on to unlink the younger segments of
 *       the same prune. The next open met {@code seg-0} then {@code seg-5} and refused to start:
 *       every restart after one slow read failed until an operator deleted the file by hand.
 *   <li><b>Unlink failure.</b> An unlink that threw left the segment unhooked from the store but
 *       its file on disk, so a later prune unlinked the younger segments around it — the same hole.
 *       It also skipped the block-count update for the segments the failed prune had already
 *       dropped.
 * </ul>
 *
 * <p>Each case is checked across a clean close (the index sidecar is written) and a crash (no
 * sidecar update, so the open takes the scan path). What must survive is exactly the retained
 * suffix: every block at or above the horizon, readable, with the tip unchanged.
 */
final class Regression_s_prune_dropped_segments_leave_a_reopenable_layout {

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

  /** One block per segment (a ~64 B record exceeds the 40 B budget), so seg id == block number. */
  private static ImmutableDb perBlockSegments(Path store) {
    return new ImmutableDb(store, new SealPolicy(40, 0, 0));
  }

  private static ImmutableDb tenBlocks(Path store) {
    ImmutableDb db = perBlockSegments(store);
    for (int i = 0; i < 10; i++) {
      db.append(i, 100L * i, hash(i), header(i), body(i)); // slots 0..900, one per segment
    }
    return db;
  }

  private static Path segment(Path store, int id) {
    return store.resolve(String.format(Locale.ROOT, "seg-%08d.dat", id));
  }

  /** The retained suffix [firstKept, 9] is intact, readable and contiguous; nothing below it. */
  private static void assertRetainedSuffix(ImmutableDb db, int firstKept) {
    assertEquals(10 - firstKept, db.size(), "block count matches the retained suffix");
    for (int b = firstKept; b <= 9; b++) {
      assertArrayEquals(
          body(b), db.atNumber(b).orElseThrow().body(), "retained block " + b + " is readable");
    }
    for (int b = 0; b < firstKept; b++) {
      assertTrue(db.atNumber(b).isEmpty(), "pruned block " + b + " is gone");
    }
    assertEquals(9, db.tip().orElseThrow().blockNo(), "tip unchanged");
  }

  /** (-) A wedged reader on seg 0, then a clean close: the reopen must succeed. */
  @Test
  @Timeout(60)
  void aDrainTimeoutThenACleanCloseReopens(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    ImmutableDb db = tenBlocks(store);
    db.segmentForTest(0).pinInflightForTest(); // a read wedged past the drain bound
    assertEquals(5, db.pruneBelow(450), "segments 0..4 are dropped");
    db.close();

    assertFalse(
        Files.exists(segment(store, 0)),
        "the drain-timed-out segment must not be left on disk to break the next open");
    try (ImmutableDb reopened = perBlockSegments(store)) {
      assertRetainedSuffix(reopened, 5);
      reopened.append(10, 1000, hash(10), header(10), body(10));
      assertEquals(10, reopened.tip().orElseThrow().blockNo(), "the reopened store appends");
    }
  }

  /** (-) The same, but the process dies instead of closing: the scan-path reopen must succeed. */
  @Test
  @Timeout(60)
  void aDrainTimeoutThenACrashReopens(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    ImmutableDb db = tenBlocks(store);
    db.sync(); // the ten blocks are durable; the crash below loses nothing the store published
    db.segmentForTest(0).pinInflightForTest();
    assertEquals(5, db.pruneBelow(450));
    // No close: the index sidecar is never rewritten, as after a kill -9.

    try (ImmutableDb reopened = perBlockSegments(store)) {
      assertRetainedSuffix(reopened, 5);
    }
  }

  /**
   * (-) An unlink fails for seg 1, then a later prune runs normally. The later prune must not
   * unlink the younger segments around the file that is still on disk, and the block count must
   * not drift.
   */
  @Test
  @Timeout(60)
  void anUnlinkFailureIsRetriedBeforeAnyYoungerSegmentIsDropped(@TempDir Path dir)
      throws Exception {
    Path store = dir.resolve("immutable");
    ImmutableDb db = tenBlocks(store);
    AtomicInteger unlinks = new AtomicInteger();
    try (AutoCloseable hook =
        RollbackUtxoStoreSupport.runAtForTest(
            RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_UNLINK,
            () -> {
              if (unlinks.incrementAndGet() == 2) { // seg 0 unlinks, seg 1 fails
                throw new StorageException("injected unlink failure");
              }
            })) {
      assertThrows(StorageException.class, () -> db.pruneBelow(450));
    }
    assertTrue(Files.exists(segment(store, 1)), "the failed unlink left seg 1 on disk");
    assertEquals(
        8, db.size(), "the failed prune still accounts for the two segments it unhooked (0 and 1)");

    db.pruneBelow(450); // the fault has cleared
    assertFalse(Files.exists(segment(store, 1)), "the next prune finishes the failed unlink");
    assertRetainedSuffix(db, 5);
    db.close();

    try (ImmutableDb reopened = perBlockSegments(store)) {
      assertRetainedSuffix(reopened, 5);
    }
  }

  /**
   * (-) The unlink keeps failing. Nothing younger may be dropped while it does, so the layout on
   * disk stays contiguous; the reopen then simply finds the still-present segment again, which a
   * later prune drops.
   */
  @Test
  @Timeout(60)
  void aPersistentUnlinkFailureDropsNothingYounger(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    ImmutableDb db = tenBlocks(store);
    AtomicInteger unlinks = new AtomicInteger();
    try (AutoCloseable hook =
        RollbackUtxoStoreSupport.runAtForTest(
            RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_UNLINK,
            () -> {
              if (unlinks.incrementAndGet() >= 2) { // seg 0 unlinks, seg 1 never does
                throw new StorageException("injected unlink failure");
              }
            })) {
      assertThrows(StorageException.class, () -> db.pruneBelow(450));
      assertThrows(StorageException.class, () -> db.pruneBelow(450));
    }
    for (int id = 1; id <= 9; id++) {
      assertTrue(Files.exists(segment(store, id)), "seg " + id + " is still on disk");
    }
    db.close();

    try (ImmutableDb reopened = perBlockSegments(store)) {
      assertRetainedSuffix(reopened, 1); // seg 1 was never unlinked, so it is found again
      assertEquals(4, reopened.pruneBelow(450), "a later prune drops segments 1..4");
      assertRetainedSuffix(reopened, 5);
    }
  }

  /** (+) Control: no wedged reader and no fault — prune, close, reopen. */
  @Test
  void anOrdinaryPruneReopens(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    ImmutableDb db = tenBlocks(store);
    assertEquals(5, db.pruneBelow(450));
    db.close();
    try (ImmutableDb reopened = perBlockSegments(store)) {
      assertRetainedSuffix(reopened, 5);
    }
  }
}
