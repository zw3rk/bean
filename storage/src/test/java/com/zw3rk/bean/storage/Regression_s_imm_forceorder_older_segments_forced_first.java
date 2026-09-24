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
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (S-IMM-FORCEORDER): a forced append must make the <b>older</b> dirty segments durable
 * before the new record it is appending, not after.
 *
 * <p><b>The defect.</b> {@code ImmutableDb.append} ran {@code active.append(…, fsync=true)} — which
 * forces the <em>new</em> segment — and only then looped over {@code segments} forcing the older
 * dirty ones, before publishing {@code durableTip = tip}. The surrounding comment shows the case
 * was recognised and the barrier ordered the wrong way round. A crash in that window leaves the
 * newest record on disk while a predecessor in the just-sealed segment is not: a hole in the middle
 * of the prefix {@code durableTip} is about to declare whole. Recovery then finds a discontinuity
 * where it expected a clean prefix.
 *
 * <p>Unreachable from {@code ChainDb} today, which appends with {@code fsync=false} and relies on
 * the coalescing {@code sync()}; reachable from any caller of the fsync'ing {@code append} overload
 * and from the public 5-argument {@code append}, which fsyncs by default.
 *
 * <p><b>Seam.</b> {@link Segment#forceRecorderForTest} records the segment id of every durability
 * force in order — the barrier's observable, rather than prose about it.
 */
final class Regression_s_imm_forceorder_older_segments_forced_first {

  private static final long SEAL_SPAN_SLOTS = 100;
  private static final SealPolicy POLICY = new SealPolicy(Long.MAX_VALUE, SEAL_SPAN_SLOTS, 0);

  @AfterEach
  void clearRecorder() {
    Segment.forceRecorderForTest = null;
  }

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

  @Test
  void aForcedAppendAfterARolloverForcesTheSealedSegmentFirst(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store, POLICY)) {
      // Two deferred appends leave segment 0 dirty — the bulk-loader shape.
      db.append(0, 0, hash(0), header(0), body(0), false);
      db.append(1, 1, hash(1), header(1), body(1), false);

      ConcurrentLinkedQueue<Integer> forced = new ConcurrentLinkedQueue<>();
      Segment.forceRecorderForTest = forced::add;

      // Past the seal span: this rolls over to segment 1 and fsyncs.
      db.append(2, 10L * SEAL_SPAN_SLOTS, hash(2), header(2), body(2), true);

      assertEquals(
          List.of(0, 1),
          List.copyOf(forced),
          "the durability barrier must run in chain order: the dirty sealed segment 0 before the"
              + " new segment 1 (S-IMM-FORCEORDER)");
      assertEquals(
          10L * SEAL_SPAN_SLOTS,
          db.tipSlot().orElseThrow(),
          "durableTip advanced to the forced record");
    }
  }

  /** Within one segment the ordering question does not arise; pin that nothing else changed. */
  @Test
  void aForcedAppendWithNoOlderDirtySegmentForcesExactlyOnce(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store, POLICY)) {
      db.append(0, 0, hash(0), header(0), body(0), true);

      ConcurrentLinkedQueue<Integer> forced = new ConcurrentLinkedQueue<>();
      Segment.forceRecorderForTest = forced::add;

      db.append(1, 1, hash(1), header(1), body(1), true);
      assertEquals(List.of(0), List.copyOf(forced), "one force, on the active segment");
    }
  }
}
