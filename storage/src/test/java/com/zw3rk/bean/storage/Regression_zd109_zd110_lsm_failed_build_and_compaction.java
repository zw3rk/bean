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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD109: run files left on disk under the next run name (a failed build whose best-effort cleanup
 * also failed) wedged every later flush with "refusing to replace existing run files". ZD110: a
 * compaction whose manifest commit failed had already published the merged run in memory and then
 * skipped closing the displaced runs, leaving memory and manifest disagreeing and the old runs'
 * mmap arenas unreachable. Both are in-process failures the live node survives, so both are tested
 * on the surviving instance. No on-disk format is involved.
 */
final class Regression_zd109_zd110_lsm_failed_build_and_compaction {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] txId(int n) {
    byte[] id = new byte[32];
    id[31] = (byte) n;
    return id;
  }

  /** (-) A flush must not wedge on leftover files under the next run name. */
  @Test
  void aFlushSurvivesLeftoverFilesUnderTheNextRunName(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK)) {
      store.put(txId(1), 0, new byte[] {1}, 1);
      store.flush(1);
      // names beyond the live run: strays under every upcoming name
      for (long seq = 1; seq < 12; seq++) {
        String name = LsmUtxoStore.runName(seq);
        for (String ext : new String[] {".dat", ".idx", ".bloom"}) {
          Path f = dir.resolve(name + ext);
          if (!Files.exists(f)) {
            Files.write(f, new byte[] {0x7f});
          }
        }
      }
      store.put(txId(2), 0, new byte[] {2}, 2);
      store.flush(2); // used to throw "refusing to replace existing run files"
      assertEquals(2, store.runCount());
      assertArrayEquals(new byte[] {1}, store.get(txId(1), 0).orElseThrow());
      assertArrayEquals(new byte[] {2}, store.get(txId(2), 0).orElseThrow());
    }
    try (LsmUtxoStore reopened = LsmUtxoStore.open(dir, BPK)) {
      assertArrayEquals(new byte[] {1}, reopened.get(txId(1), 0).orElseThrow());
      assertArrayEquals(new byte[] {2}, reopened.get(txId(2), 0).orElseThrow());
    }
  }

  /** (+) Control: with no leftovers the first flushes use the first names, unchanged. */
  @Test
  void withoutLeftoversFlushesProceedNormally(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK)) {
      store.put(txId(1), 0, new byte[] {1}, 1);
      store.flush(1);
      store.put(txId(2), 0, new byte[] {2}, 2);
      store.flush(2);
      assertEquals(2, store.runCount());
    }
  }

  /** (-) A failed compaction commit publishes nothing and leaves the store compactable. */
  @Test
  void aFailedCompactionCommitPublishesNothingAndCanBeRetried(@TempDir Path dir)
      throws Exception {
    for (RollbackUtxoStoreSupport.FaultPoint step :
        java.util.List.of(
            RollbackUtxoStoreSupport.FaultPoint.MANIFEST_TEMP_FSYNC,
            RollbackUtxoStoreSupport.FaultPoint.MANIFEST_PUBLISH)) {
      Path root = dir.resolve(step.name().toLowerCase());
      try (LsmUtxoStore store = LsmUtxoStore.create(root, BPK, 2)) {
        store.put(txId(1), 0, new byte[] {1}, 1);
        store.flush(1);
        store.put(txId(2), 0, new byte[] {2}, 2);
        store.flush(2);
        assertEquals(2, store.runCount());

        try (AutoCloseable hook =
            RollbackUtxoStoreSupport.runAtForTest(
                step,
                () -> {
                  throw new RollbackUtxoStoreSupport.InjectedFailure(step.name());
                })) {
          assertThrows(
              RollbackUtxoStoreSupport.InjectedFailure.class, store::compactOnce, step.name());
        }

        assertEquals(
            2, store.runCount(), step.name() + ": the failed merge must not replace the runs");
        assertArrayEquals(new byte[] {1}, store.get(txId(1), 0).orElseThrow(), step.name());
        assertArrayEquals(new byte[] {2}, store.get(txId(2), 0).orElseThrow(), step.name());

        assertTrue(store.compactOnce(), step.name() + ": the retry must not wedge");
        assertEquals(1, store.runCount(), step.name());
        assertArrayEquals(new byte[] {1}, store.get(txId(1), 0).orElseThrow(), step.name());
        assertArrayEquals(new byte[] {2}, store.get(txId(2), 0).orElseThrow(), step.name());
      }
      try (LsmUtxoStore reopened = LsmUtxoStore.open(root, BPK, 2)) {
        assertArrayEquals(new byte[] {1}, reopened.get(txId(1), 0).orElseThrow(), step.name());
        assertArrayEquals(new byte[] {2}, reopened.get(txId(2), 0).orElseThrow(), step.name());
      }
    }
  }
}
