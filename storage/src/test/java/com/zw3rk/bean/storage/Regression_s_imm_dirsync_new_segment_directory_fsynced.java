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
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (S-IMM-DIRSYNC): a newly created segment file must have its <b>directory entry</b>
 * fsync'd before any record is written into it.
 *
 * <p><b>The defect.</b> {@code ImmutableDb.append} rolled over with {@code openSegment(id + 1)} +
 * {@code scan()} and never called {@code forceDirectory(dir)}. Every sibling store in the module
 * fsyncs the directory after a create or an unlink ({@code UtxoRun}, {@code LsmUtxoStore}, {@code
 * VolatileFragmentStore}, {@code EbTxStore}); the settled store did it only for the index-sidecar
 * rename. fsync'ing a file's <em>contents</em> does not make the directory entry that names it
 * durable, so a crash after {@code sync()} returned could lose the whole new segment — up to 512
 * MiB of settled blocks. The store reopens happily with a silently regressed tip, while {@code
 * durableTip} (the clamp for the UTxO-overlay checkpoint) had already promised those blocks.
 *
 * <p><b>Seam.</b> {@link RollbackUtxoStoreSupport.FaultPoint#IMMUTABLE_SEGMENT_DIRECTORY_FSYNC}
 * fires immediately after the barrier, in the same shape as the store's index-sidecar points. The
 * hook observes the segment file's length at that instant, which is what pins the barrier to
 * <em>before</em> the first record rather than merely somewhere in the append path.
 */
final class Regression_s_imm_dirsync_new_segment_directory_fsynced {

  private static final long SEAL_SPAN_SLOTS = 100;
  private static final SealPolicy POLICY = new SealPolicy(Long.MAX_VALUE, SEAL_SPAN_SLOTS, 0);

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    h[30] = (byte) (b >> 8);
    return h;
  }

  private static byte[] header(int b) {
    return new byte[] {(byte) (b + 100)};
  }

  private static byte[] body(int b) {
    return new byte[] {(byte) b, (byte) (b + 1), (byte) (b + 2)};
  }

  private static Path segment(Path store, int id) {
    return store.resolve("seg-" + String.format(Locale.ROOT, "%08d", id) + ".dat");
  }

  /** The very first segment of a fresh store is created at open; that create needs the barrier. */
  @Test
  void theFirstSegmentOfAFreshStoreIsDirectoryFsynced(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    AtomicInteger barriers = new AtomicInteger();
    try (AutoCloseable hook =
        RollbackUtxoStoreSupport.runAtForTest(
            RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_DIRECTORY_FSYNC,
            barriers::incrementAndGet)) {
      try (ImmutableDb db = new ImmutableDb(store, POLICY)) {
        assertEquals(
            1,
            barriers.get(),
            "creating seg-00000000 must fsync the directory that names it (S-IMM-DIRSYNC)");
        db.append(0, 0, hash(0), header(0), body(0));
      }
    }
  }

  /**
   * The rollover case the finding names: a seal opens a fresh segment mid-follow, and its directory
   * entry must be durable before the first settled block lands in it.
   */
  @Test
  void aRolledOverSegmentIsDirectoryFsyncedBeforeItsFirstRecord(@TempDir Path dir)
      throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store, POLICY)) {
      db.append(0, 0, hash(0), header(0), body(0));
      db.append(1, 1, hash(1), header(1), body(1));

      AtomicInteger barriers = new AtomicInteger();
      AtomicInteger nonEmptyAtBarrier = new AtomicInteger();
      try (AutoCloseable hook =
          RollbackUtxoStoreSupport.runAtForTest(
              RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_DIRECTORY_FSYNC,
              () -> {
                barriers.incrementAndGet();
                try {
                  if (Files.size(segment(store, 1)) != 0) {
                    nonEmptyAtBarrier.incrementAndGet();
                  }
                } catch (java.io.IOException notYetVisible) {
                  nonEmptyAtBarrier.incrementAndGet();
                }
              })) {
        // Past the seal span: this append rolls over to seg-00000001.
        db.append(2, 10L * SEAL_SPAN_SLOTS, hash(2), header(2), body(2));
      }
      assertTrue(Files.exists(segment(store, 1)), "the seal rolled over to a fresh segment");
      assertEquals(
          1,
          barriers.get(),
          "the rollover must fsync the directory that names the new segment (S-IMM-DIRSYNC)");
      assertEquals(
          0,
          nonEmptyAtBarrier.get(),
          "the barrier must precede the new segment's first record, not follow it");
    }
  }
}
