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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (RCA a09faa6f): the LSM UTxO store had NO single-writer exclusivity, so multiple JVMs
 * could open the same directory at once. Every {@link LsmUtxoStore#create}/{@link
 * LsmUtxoStore#bootstrap} wipes stray run files ({@code deleteRunFilesNotIn(dir, Set.of())}) and
 * {@link LsmUtxoStore#open} discards any run not in the manifest — so a second writer's open
 * deletes the first writer's <b>live</b> runs, and each process races to unlink the others' {@code
 * run-*.idx}/{@code .dat}/{@code .bloom} → a {@code NoSuchFileException} crash-loop that nobody can
 * recover. On one deployment host an orphaned old-bundle leios JVM (never killed on redeploy) plus
 * two fresh ones drove exactly this against one {@code db/leios/utxo-overlay-lsm}.
 *
 * <p>The durable fix is an OS advisory {@link java.nio.channels.FileLock} on {@code <dir>/LOCK}
 * acquired at every store-open (create/open/bootstrap) and held for the store's lifetime: a second
 * opener fails fast with a clear diagnostic <i>before</i> touching any run file, so the first
 * writer's data is untouched. A crashed holder's lock is auto-released by the OS on JVM exit, so a
 * legitimate fresh start always re-acquires it — no stale-lock deadlock, no manual lock-breaking.
 */
final class Regression_lsm_single_writer_lock {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] key(int fill) {
    byte[] k = new byte[32];
    Arrays.fill(k, (byte) fill);
    return k;
  }

  /**
   * Count the on-disk {@code run-*.idx} files — the live-run inventory a second writer would wipe.
   */
  private static long runIdxCount(Path dir) throws Exception {
    long n = 0;
    try (DirectoryStream<Path> s = Files.newDirectoryStream(dir, "run-*.idx")) {
      for (Path ignored : s) {
        n++;
      }
    }
    return n;
  }

  /**
   * (-) A second open of a directory already owned by a live store MUST fail fast (clear exception)
   * and MUST NOT delete or corrupt the first store's runs. Covers the exact RCA path: a second
   * {@code create} (which would {@code deleteRunFilesNotIn(Set.of())}, wiping everything) and a
   * second {@code open} (which discards runs absent from a manifest it is mid-rewriting).
   */
  @Test
  void secondOpenOnLockedDirFailsFastAndPreservesRuns(@TempDir Path dir) throws Exception {
    byte[] a = key(0xA1);
    try (LsmUtxoStore first = LsmUtxoStore.create(dir, BPK)) {
      first.put(a, 0, new byte[] {1, 2, 3}, 1);
      first.flush(1); // materialise a run on disk
      assertEquals(1, first.runCount(), "sanity: one durable run before the intrusion");
      assertEquals(1, runIdxCount(dir), "sanity: one run-*.idx on disk before the intrusion");

      // A second writer must be refused — both the destructive create() path and the open() path.
      IllegalStateException createEx =
          assertThrows(
              IllegalStateException.class,
              () -> LsmUtxoStore.create(dir, BPK).close(),
              "a second create() on a locked store dir must be refused");
      assertTrue(
          createEx.getMessage().toLowerCase().contains("lock"),
          "the diagnostic must name the lock, was: " + createEx.getMessage());
      assertThrows(
          IllegalStateException.class,
          () -> LsmUtxoStore.open(dir, BPK).close(),
          "a second open() on a locked store dir must be refused");

      // The first writer's runs are intact — the second opener never reached its delete step.
      assertEquals(1, first.runCount(), "the live run must survive the refused second open");
      assertEquals(1, runIdxCount(dir), "the run-*.idx must still be on disk after the refusal");
      assertTrue(first.get(a, 0).isPresent(), "the value must still be readable after the refusal");
    }
  }

  /**
   * (+) After the first store closes (releasing the lock), a fresh open on the same directory
   * SUCCEEDS and sees the durable data — proving the lock is per-lifetime, not permanent (no
   * stale-lock deadlock).
   */
  @Test
  void reopenAfterCloseSucceeds(@TempDir Path dir) throws Exception {
    byte[] a = key(0xB2);
    try (LsmUtxoStore first = LsmUtxoStore.create(dir, BPK)) {
      first.put(a, 0, new byte[] {7, 8, 9}, 1);
      first.flush(1);
    } // close() releases the lock here

    try (LsmUtxoStore reopened = LsmUtxoStore.open(dir, BPK)) {
      assertTrue(
          reopened.get(a, 0).isPresent(),
          "a fresh open after close must acquire the lock and read");
    }
  }
}
