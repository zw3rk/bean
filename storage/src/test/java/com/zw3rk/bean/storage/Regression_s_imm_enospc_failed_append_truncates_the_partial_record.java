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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (S-IMM-ENOSPC): a <em>failed</em> record append must leave the segment exactly as long
 * as its last complete record, and the torn-tail heal must not run before the caller has accepted
 * the scan.
 *
 * <p><b>The defect, first half.</b> {@code Segment.append}'s {@code catch (IOException)} rethrew
 * with no {@code truncate(appendOffset)}. A write that fails part-way — the darwin-2 ENOSPC of
 * 2026-09-13 — therefore left the file longer than {@code appendOffset} with the front of a record
 * past it, while the process kept running. The next (shorter) record does not cover the leftover
 * bytes, so a suffix of the failed body survives past the new end; on reopen the lenient tail scan
 * can emit that garbage as a record whenever its length fields happen to fit, and the store then
 * fails to open on {@code discontinuous immutable block numbers}. This is distinct from a
 * <em>crash</em> mid-append ({@code IMMUTABLE_SEGMENT_APPEND_IDENTITY}, BEAN-AR-20260818-07), where
 * the process is gone and only recovery can heal; here the append itself is still on the stack and
 * must clean up after itself.
 *
 * <p><b>The defect, second half.</b> {@code Segment.scan} healed the torn tail <em>in place</em>
 * (truncate + force) before {@code ImmutableDb.openAndScanSegments} ran its identity and continuity
 * checks. So an open that then fails had already irreversibly shortened the segment — the operator
 * is left with a store that will not open and less data than it had.
 */
final class Regression_s_imm_enospc_failed_append_truncates_the_partial_record {

  private static final SealPolicy POLICY = new SealPolicy(Long.MAX_VALUE, Long.MAX_VALUE, 0);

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

  /** The store's on-disk record framing, for hand-written corruption. */
  private static byte[] record(long blockNo, long slotNo, byte[] h, byte[] hdr, byte[] bdy) {
    ByteBuffer out =
        ByteBuffer.allocate(8 + 8 + 4 + h.length + 4 + hdr.length + 4 + bdy.length)
            .putLong(blockNo)
            .putLong(slotNo)
            .putInt(h.length)
            .put(h)
            .putInt(hdr.length)
            .put(hdr)
            .putInt(bdy.length)
            .put(bdy);
    return out.array();
  }

  private static void appendRaw(Path file, byte[] bytes) throws IOException {
    try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
      ch.write(ByteBuffer.wrap(bytes), ch.size());
    }
  }

  /**
   * First half: the append's own IO-failure path truncates the partial record off disk, so the next
   * append cannot leave a stale suffix behind it.
   */
  @Test
  void aFailedAppendLeavesTheSegmentAtItsLastCompleteRecord(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store, POLICY)) {
      db.append(0, 10, hash(0), header(0), body(0));
      db.append(1, 20, hash(1), header(1), body(1));
      long clean = Files.size(segment(store, 0));

      // A big body, so the failed record is far longer than the short one that follows it — the
      // shape in which a stale suffix survives a later append.
      byte[] big = new byte[4096];
      try (AutoCloseable hook =
          RollbackUtxoStoreSupport.runAtForTest(
              RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_APPEND_WRITE_FAILURE,
              () -> {
                throw new RollbackUtxoStoreSupport.InjectedFailure("ENOSPC mid-record");
              })) {
        assertThrows(
            StorageException.class,
            () -> db.append(2, 30, hash(2), header(2), big),
            "the failed append surfaces");
      }

      assertEquals(
          clean,
          Files.size(segment(store, 0)),
          "a failed append must leave no partial record on disk (S-IMM-ENOSPC)");

      // And the store keeps working: the retry lands cleanly and everything reads back.
      db.append(2, 30, hash(2), header(2), body(2));
      assertEquals(3, db.size());
    }

    try (ImmutableDb reopened = new ImmutableDb(store, POLICY)) {
      assertEquals(3, reopened.size(), "the store reopens with exactly the complete records");
      assertTrue(
          java.util.Arrays.equals(body(2), reopened.atNumber(2).orElseThrow().body()),
          "and the retried record is the one on disk");
    }
  }

  /**
   * Second half: an open that fails its identity/continuity checks must leave the segment file
   * byte-for-byte as it found it. The heal is irreversible, so it may only run once the caller has
   * accepted the scan.
   */
  @Test
  void aFailedOpenDoesNotShortenTheSegmentItRejected(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store, POLICY)) {
      db.append(0, 10, hash(0), header(0), body(0));
      db.append(1, 20, hash(1), header(1), body(1));
    }
    Path seg = segment(store, 0);
    Files.deleteIfExists(store.resolve("index")); // force the scanning open, not the sidecar one

    // A complete but DUPLICATE record (block 1 again), which the scan happily returns and the
    // caller's continuity check then rejects, plus a torn tail behind it.
    appendRaw(seg, record(1, 20, hash(1), header(1), body(1)));
    appendRaw(seg, new byte[] {1, 2, 3});
    long corrupted = Files.size(seg);

    assertThrows(
        RuntimeException.class, () -> new ImmutableDb(store, POLICY), "the open rejects the store");
    assertEquals(
        corrupted,
        Files.size(seg),
        "a rejected store keeps every byte it had — the heal must run past the caller's"
            + " acceptance, not before it (S-IMM-ENOSPC)");
  }

  /** And on an open that IS accepted, the torn tail is still healed on disk (AR-07 stands). */
  @Test
  void anAcceptedOpenStillHealsTheTornTail(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store, POLICY)) {
      db.append(0, 10, hash(0), header(0), body(0));
      db.append(1, 20, hash(1), header(1), body(1));
    }
    Path seg = segment(store, 0);
    Files.deleteIfExists(store.resolve("index"));
    long clean = Files.size(seg);
    appendRaw(seg, new byte[] {1, 2, 3});

    try (ImmutableDb recovered = new ImmutableDb(store, POLICY)) {
      assertEquals(2, recovered.size(), "the complete records are recovered");
    }
    assertEquals(clean, Files.size(seg), "the torn tail is gone from disk after a clean open");
  }
}
