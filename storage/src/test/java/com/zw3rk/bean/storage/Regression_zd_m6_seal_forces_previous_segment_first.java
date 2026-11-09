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

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (M6): a seal must force the segment it seals before the next segment's directory entry
 * is published. Reopen scans every segment but the highest with a complete-tail check, so a crash
 * between the directory fsync and the old segment's force would leave a torn non-tail and the store
 * would not open. Production settlement appends with {@code fsync=false}, which used to skip the
 * older-segment force entirely.
 */
final class Regression_zd_m6_seal_forces_previous_segment_first {

  private static final long SEAL_SPAN_SLOTS = 100;
  private static final SealPolicy POLICY = new SealPolicy(Long.MAX_VALUE, SEAL_SPAN_SLOTS, 0);

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[31] = (byte) b;
    return h;
  }

  private static void append(ImmutableDb db, int n, long slot) {
    db.append(n, slot, hash(n), new byte[] {(byte) n}, new byte[] {1, 2, 3}, false);
  }

  /** (+) The previous segment is already forced when the new segment's directory is fsynced. */
  @Test
  void aDeferredSealForcesThePreviousSegmentBeforeTheDirectoryBarrier(@TempDir Path dir)
      throws Exception {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"), POLICY)) {
      append(db, 0, 0);
      append(db, 1, 1);
      long before = db.fsyncCount();
      AtomicLong atBarrier = new AtomicLong(-1);
      try (AutoCloseable hook =
          RollbackUtxoStoreSupport.runAtForTest(
              RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_DIRECTORY_FSYNC,
              () -> atBarrier.set(db.fsyncCount()))) {
        append(db, 2, 10L * SEAL_SPAN_SLOTS); // rolls over; fsync=false
      }
      assertEquals(before + 1, atBarrier.get(), "old segment forced before the barrier");
    }
  }

  /** (-) A deferred append that does not seal forces nothing: the fix is per seal, not per block. */
  @Test
  void aDeferredAppendWithoutASealStillForcesNothing(@TempDir Path dir)
      throws Exception {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"), POLICY)) {
      append(db, 0, 0);
      long before = db.fsyncCount();
      append(db, 1, 1);
      assertEquals(before, db.fsyncCount());
    }
  }
}
