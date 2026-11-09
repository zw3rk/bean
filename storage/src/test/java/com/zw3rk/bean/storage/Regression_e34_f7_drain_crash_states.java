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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * E34 review F7: two crash states of the in-place drain, constructed on disk (the reviewer's
 * probes also killed a draining child at random points; these pin the two states that matter).
 *
 * <ul>
 *   <li><b>Empty data file beside a full drain file</b>: a crash between {@code finishDrain}'s
 *       {@code truncate(0)} and its rename. A reopen must resume as a drain and finish it.
 *   <li><b>Records in both files</b>: moved records fsynced into the drain file, the data file not
 *       yet truncated below them. A reopen must hold one entry per key, all readable, and the
 *       next collection must converge on the exact survivor set.
 * </ul>
 */
final class Regression_e34_f7_drain_crash_states {

  private static final int N = 300;
  private static final long FRONTIER = 250;
  /** Even slots certified (kept); odd slots below the frontier are droppable. */
  private static final int EXPECTED_AFTER = N / 2 + (int) (N - FRONTIER) / 2;

  private static byte[] eb(int n) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) 0x5A);
    h[30] = (byte) (n >> 8);
    h[31] = (byte) n;
    return h;
  }

  private static List<byte[]> body(int slot) {
    byte[] b = new byte[2_000 + (slot * 37) % 3_000];
    for (int i = 0; i < b.length; i++) {
      b[i] = (byte) (slot * 31 + i);
    }
    return List.of(b);
  }

  private static void populate(Path dir, int from, int to) {
    try (EbTxStore s = new EbTxStore(dir)) {
      for (int i = from; i < to; i++) {
        s.put(i, eb(i), body(i));
      }
    }
  }

  private static void assertReads(EbTxStore s, int slot, String when) {
    assertArrayEquals(
        body(slot).get(0), s.get(slot, eb(slot)).orElseThrow().get(0), when + ": slot " + slot);
  }

  /** Arm the store as after the boot re-fold (evens certified) and run the collection. */
  private static void collect(EbTxStore s) {
    for (int i = 0; i < N; i += 2) {
      s.markCertified(i, eb(i));
    }
    s.markCertifiedSetComplete();
    s.pruneUncertifiedBelow(FRONTIER);
  }

  /** Every certified record and every record at/above the frontier reads back intact. */
  private static void assertSurvivors(Path dir, String when) {
    try (EbTxStore s = new EbTxStore(dir)) {
      for (int i = 0; i < N; i++) {
        if (i % 2 == 0 || i >= FRONTIER) {
          assertReads(s, i, when);
        }
      }
    }
  }

  /** (+) finishDrain truncated the data file but the rename did not land. */
  @Test
  void anEmptyDataFileBesideAFullDrainFileIsResumedAndFinished(@TempDir Path dir)
      throws IOException {
    populate(dir, 0, N);
    Files.move(dir.resolve(EbTxStore.DATA_FILE), dir.resolve(EbTxStore.DRAIN_FILE));
    Files.createFile(dir.resolve(EbTxStore.DATA_FILE));

    try (EbTxStore s = new EbTxStore(dir)) {
      assertEquals(N, s.size(), "the drain file's records are indexed");
      for (int i = 0; i < N; i++) {
        assertReads(s, i, "after reopen");
      }
      s.put(5000, eb(5000), body(5000)); // a write during the resumed drain lands too
      collect(s);
      assertFalse(Files.exists(dir.resolve(EbTxStore.DRAIN_FILE)), "the resumed drain finished");
      // The first tick only finishes the drain (the data file was already empty, so nothing was
      // filtered); every record is kept. The next tick rewrites and converges.
      assertEquals(N + 1, s.size(), "the finishing tick drops nothing");
      for (int i = 0; i < N; i++) {
        assertReads(s, i, "after the finishing tick");
      }
      assertEquals(N / 2 - (N - (int) FRONTIER) / 2, s.pruneUncertifiedBelow(FRONTIER));
      assertEquals(EXPECTED_AFTER + 1, s.size(), "the next tick converges");
      assertReads(s, 5000, "after convergence");
    }
    assertSurvivors(dir, "after the resumed drain, reopened");
    try (EbTxStore again = new EbTxStore(dir)) {
      assertEquals(EXPECTED_AFTER + 1, again.size());
      assertReads(again, 5000, "reopened");
    }
  }

  /** (+) Moved records fsynced into .drain, the data file not yet truncated below them. */
  @Test
  void recordsInBothFilesResolveToOneEntryAndConverge(@TempDir Path dir, @TempDir Path tail)
      throws IOException {
    populate(dir, 0, N);
    populate(tail, N - 40, N); // the "moved" tail: identical bytes, laid out as a fresh file
    Files.copy(
        tail.resolve(EbTxStore.DATA_FILE),
        dir.resolve(EbTxStore.DRAIN_FILE),
        StandardCopyOption.REPLACE_EXISTING);

    long size;
    try (EbTxStore s = new EbTxStore(dir)) {
      assertEquals(N, s.size(), "one entry per key, not N + 40");
      for (int i = 0; i < N; i++) {
        assertReads(s, i, "with duplicates");
      }
      collect(s);
      assertFalse(Files.exists(dir.resolve(EbTxStore.DRAIN_FILE)), "the drain finished");
      assertEquals(EXPECTED_AFTER, s.size(), "converged on the exact survivor set");
      for (int i = 1; i < FRONTIER; i += 2) {
        assertFalse(s.contains(i, eb(i)), "uncertified below the frontier dropped: " + i);
      }
      size = s.size();
    }
    assertSurvivors(dir, "after convergence");
    try (EbTxStore again = new EbTxStore(dir)) {
      assertEquals(size, again.size(), "a reopen sees the same distinct set");
      assertTrue(again.dataFileLength() > 0);
    }
  }
}
