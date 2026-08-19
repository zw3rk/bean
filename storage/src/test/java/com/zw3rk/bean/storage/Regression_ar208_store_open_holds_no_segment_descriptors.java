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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * AR2-08 — opening the STORE must not cost a descriptor per retained segment.
 *
 * <p>BEAN-AR-20260818-20 made {@code Segment}'s {@code FileChannel} lazy so that a retained segment
 * costs nothing until it is read. That was refuted at the store level: {@code ImmutableDb.loadIndex}
 * authenticates the persisted sidecar against the record bytes by walking an identity cursor per
 * recorded segment, and the cursor's first act ({@code channel().size()}) opened <em>and cached</em>
 * the descriptor; {@code IdentityCursor.close()} released only the mmap arena. The recovery scan
 * path did the same. Every successful open therefore held one descriptor per retained segment for
 * the store's lifetime — the exact EMFILE crash-loop -20 claimed to close (archival {@code
 * RetentionPolicy.none()}, 512 MiB segments, macOS soft limit 256 ⇒ ~128 GiB of chain).
 *
 * <p>The tests below assert on {@link ImmutableDb#heldSegmentDescriptorCountForTest()} rather than
 * on {@code Segment.CHANNEL_OPENS}: the open COUNT cannot tell the two behaviours apart (both walks
 * open each file once), only whether the descriptor is still HELD afterwards can. The -20 pinning
 * test asserted laziness of a bare {@code Segment} construction and so never saw this.
 */
final class Regression_ar208_store_open_holds_no_segment_descriptors {

  private static final int BLOCKS = 12;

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

  /** A store that seals after every block (< one record ≈ 64 B) — one block per segment. */
  private static ImmutableDb perBlockSegments(Path store) {
    return new ImmutableDb(store, new SealPolicy(40, 0, 0));
  }

  /** Populate BLOCKS blocks in BLOCKS segments and close so the sidecar is published. */
  private static void seed(Path store) {
    try (ImmutableDb db = perBlockSegments(store)) {
      for (int i = 0; i < BLOCKS; i++) {
        db.append(i, i, hash(i), header(i), body(i));
      }
    }
  }

  private static void assertEveryBlockReadable(ImmutableDb db) {
    for (int i = 0; i < BLOCKS; i++) {
      ImmutableDb.StoredBlock block =
          db.atNumber(i).orElseThrow(() -> new AssertionError("settled block went missing"));
      assertArrayEquals(body(i), block.body(), "released descriptors must reopen on demand");
    }
  }

  @Test
  void theSidecarFastOpenHoldsNoDescriptorPerRetainedSegment(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    seed(store);

    try (ImmutableDb db = perBlockSegments(store)) {
      assertEquals(
          0, db.recoveryScanCountForTest(), "precondition: this open must take the sidecar path");
      assertEquals(
          BLOCKS, db.size(), "precondition: every seeded block is indexed from the sidecar");
      assertEquals(
          0,
          db.heldSegmentDescriptorCountForTest(),
          "the sidecar identity walk must release each segment's descriptor after mapping it — "
              + "holding one per retained segment is the EMFILE cliff -20 claimed to close");
      assertEveryBlockReadable(db);
    }
  }

  @Test
  void descriptorsAccrueOnlyForSegmentsActuallyRead(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    seed(store);

    try (ImmutableDb db = perBlockSegments(store)) {
      assertEquals(0, db.heldSegmentDescriptorCountForTest(), "nothing read yet, nothing held");

      db.atNumber(3).orElseThrow();
      assertEquals(
          1,
          db.heldSegmentDescriptorCountForTest(),
          "reading one block must cost exactly one descriptor — the segment it lives in");
      assertTrue(db.segmentForTest(3).hasOpenChannel(), "and it must be THAT segment's descriptor");

      db.atNumber(7).orElseThrow();
      assertEquals(
          2, db.heldSegmentDescriptorCountForTest(), "a second segment read costs a second one");
      assertTrue(db.segmentForTest(7).hasOpenChannel());

      db.atNumber(3).orElseThrow();
      assertEquals(2, db.heldSegmentDescriptorCountForTest(), "re-reading reuses the cached one");
    }
  }

  @Test
  void aDescriptorIsNeverReleasedUnderAnInFlightRead(@TempDir Path dir) {
    // The other half of the fix's contract: an intermittent ClosedChannelException on the
    // block-fetch path would be worse than the bounded startup failure being closed here, so the
    // release must decline while a reader may be mid-read (Segment#releaseChannel's inflight guard).
    Path store = dir.resolve("immutable");
    seed(store);

    try (ImmutableDb db = perBlockSegments(store)) {
      db.atNumber(3).orElseThrow();
      Segment seg = db.segmentForTest(3);
      assertTrue(seg.hasOpenChannel(), "precondition: the read opened this segment's descriptor");

      seg.pinInflightForTest(); // a reader wedged mid-access
      assertFalse(seg.releaseChannel(), "a descriptor in use must not be released");
      assertTrue(seg.hasOpenChannel(), "a reader must never observe a closed channel");
      assertArrayEquals(body(3), db.atNumber(3).orElseThrow().body(), "and the read still works");
    }
  }

  @Test
  void theRecoveryScanOpenHoldsNoDescriptorPerRetainedSegment(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    seed(store);
    Files.delete(store.resolve("index")); // force the authoritative segment scan

    try (ImmutableDb db = perBlockSegments(store)) {
      assertEquals(
          BLOCKS, db.recoveryScanCountForTest(), "precondition: this open scanned every segment");
      assertTrue(
          db.heldSegmentDescriptorCountForTest() <= 1,
          "the recovery scan must release each sealed segment's descriptor once scanned; only the"
              + " append tail may keep one, but held="
              + db.heldSegmentDescriptorCountForTest());
      assertEveryBlockReadable(db);
    }
  }

  @Test
  void theBoundedReadOnlyOpenHoldsNoDescriptorPerRetainedSegment(@TempDir Path dir) {
    Path store = dir.resolve("immutable");
    seed(store);

    try (ImmutableDb db = ImmutableDb.openReadOnly(store, 10_000)) {
      assertEquals(BLOCKS, db.size(), "precondition: the bounded audit indexed every block");
      assertTrue(
          db.heldSegmentDescriptorCountForTest() <= 1,
          "a diagnostics open walks every segment but must not hold every descriptor, held="
              + db.heldSegmentDescriptorCountForTest());
      assertEveryBlockReadable(db);
    }
  }
}
