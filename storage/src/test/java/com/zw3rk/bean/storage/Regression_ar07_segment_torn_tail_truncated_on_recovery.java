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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (BEAN-AR-20260818-07): crash recovery of a torn segment tail must heal the <b>file</b>,
 * not just the in-memory append offset.
 *
 * <p><b>The defect.</b> {@code Segment.scan} dropped a half-written tail record by setting {@code
 * appendOffset} to the end of the last complete record and never calling {@code channel.truncate} —
 * so the leftover bytes stayed on disk past the recovered end of the segment. While that segment is
 * still the tail it is scanned leniently and nobody notices. The moment it is <b>sealed</b> (the
 * default policy seals at every epoch boundary and at 512 MiB) it is no longer the highest segment,
 * so every later open scans it with {@code requireCompleteTail} — and the leftover bytes make that
 * throw {@link StorageException} on <em>every</em> open, forever: an unbootable node that only a
 * hand-deletion of the segment recovers. The sidecar cannot paper over it either — {@code loadIndex}
 * compares the recorded {@code byteLen} against {@code Files.size} and discards itself on mismatch.
 *
 * <p>{@code EbTxStore.scan} already truncates to the last good offset for exactly this reason; the
 * discipline existed in the module and had not been applied to {@code Segment}.
 *
 * <p><b>Seam.</b> {@link RollbackUtxoStoreSupport.FaultPoint#IMMUTABLE_SEGMENT_APPEND_IDENTITY} — the
 * module's existing fault harness — fires between a record's identity bytes and its header/body,
 * which is precisely where a real crash tears the append.
 */
final class Regression_ar07_segment_torn_tail_truncated_on_recovery {

  /** Seal when a block arrives this many slots past the active segment's first block. */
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

  /**
   * Append three clean blocks, then tear the fourth append after its identity bytes. Returns the
   * segment length the three clean records occupy — what recovery must restore the file to.
   */
  private static long tearTheTail(Path store) throws Exception {
    long clean;
    ImmutableDb db = new ImmutableDb(store, POLICY);
    for (int i = 0; i < 3; i++) {
      db.append(i, 10L * i, hash(i), header(i), body(i));
    }
    clean = Files.size(segment(store, 0));
    try (AutoCloseable hook =
        RollbackUtxoStoreSupport.runAtForTest(
            RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_APPEND_IDENTITY,
            () -> {
              throw new RollbackUtxoStoreSupport.InjectedFailure("crash mid-record-append");
            })) {
      assertThrows(
          RuntimeException.class,
          () -> db.append(3, 30, hash(3), header(3), body(3)),
          "the injected fault propagates out of the append");
    }
    assertTrue(
        Files.size(segment(store, 0)) > clean,
        "the torn identity bytes are on disk past the last complete record");
    db.close(); // the sidecar records the pre-tear byteLen; the file is longer
    return clean;
  }

  /**
   * The primary on-disk assertion: after crash recovery has re-opened the store, the segment file is
   * exactly as long as its complete records — the leftover bytes are gone, not merely skipped.
   */
  @Test
  void recoveryTruncatesTheTornTailOffDisk(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    long clean = tearTheTail(store);

    try (ImmutableDb recovered = new ImmutableDb(store, POLICY)) {
      assertEquals(3, recovered.size(), "the three complete records are recovered");
      assertEquals(
          clean,
          Files.size(segment(store, 0)),
          "recovery truncated the segment to its last complete record");
    }
  }

  /**
   * And the consequence that makes it a High: once the recovered segment is sealed (the next block
   * lands past the seal span, so segment 0 stops being the tail), every later open scans it demanding
   * a complete tail. With the leftover bytes still there that open throws forever.
   */
  @Test
  void aSealedSegmentThatOnceHadATornTailStillOpens(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    tearTheTail(store);

    // Re-follow after the crash and keep going: the next block is past the seal span, so segment 0
    // is sealed and block 3 opens segment 1.
    try (ImmutableDb resumed = new ImmutableDb(store, POLICY)) {
      resumed.append(3, 10L * SEAL_SPAN_SLOTS, hash(3), header(3), body(3));
    }
    assertTrue(Files.exists(segment(store, 1)), "the seal rolled over to a fresh segment");

    try (ImmutableDb reopened = new ImmutableDb(store, POLICY)) {
      assertEquals(4, reopened.size(), "a writable reopen past the seal must not crash-loop");
      assertArrayEquals(
          body(0), reopened.atNumber(0).orElseThrow().body(), "block 0 still readable");
    }
    // The strict (read-only diagnostics) open demands a complete tail on EVERY segment, sealed or
    // not — the same requirement, with no lenient tail exemption anywhere.
    try (ImmutableDb strict = ImmutableDb.openReadOnly(store, 1_000)) {
      assertEquals(4, strict.size(), "a strict read-only open of the healed store succeeds");
    }
  }
}
