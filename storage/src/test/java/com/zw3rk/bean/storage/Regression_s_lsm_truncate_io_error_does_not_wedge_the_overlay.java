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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (S-LSM-TRUNCATE): an IO error while deleting the superseded run files must not wedge
 * every later flush.
 *
 * <p><b>The defect.</b> {@code truncate()} did {@code runs.set(List.of())}, {@code nextRunSeq = 0},
 * {@code persistManifest()} and <em>then</em> {@code deleteRunFiles(…)}, which can throw. An IO
 * error there left {@code run-00000000.*} on disk with {@code nextRunSeq == 0}, so the very next
 * flush tried to build a run under a name whose files still existed and hit {@code UtxoRun}'s
 * "refusing to replace existing run files" — the live UTxO overlay wedged until restart. The throw
 * also escaped {@code SnapshotUtxoLsm.reset} before {@code head}, {@code volatilePoints} and {@code
 * undoLog} were reset, so the in-memory overlay kept pointing at state the store had just dropped.
 *
 * <p><b>The fix is not the one the review prescribed.</b> "Delete before committing the empty
 * manifest" would trade this wedge for a worse one: a crash between the first delete and the
 * manifest commit leaves a manifest naming run files that are gone, and the store no longer opens
 * at all. The manifest is the authority, so it is still committed first; what changes is that
 * {@code nextRunSeq} is never rewound (so a surviving file can never collide with a future run
 * name), the in-memory reset happens in a {@code finally}, and the post-commit delete — which by
 * then is removing files the manifest no longer references, exactly the orphans {@code
 * deleteRunFilesNotIn} sweeps at the next open — is best-effort and warns instead of throwing.
 *
 * <p><b>Seam.</b> {@link RollbackUtxoStoreSupport.FaultPoint#AFTER_OLD_RUN_DELETE} fires between the
 * three files of a run, so the injected failure leaves a genuine half-deleted run behind — the same
 * state a real {@code deleteIfExists} failure leaves.
 */
final class Regression_s_lsm_truncate_io_error_does_not_wedge_the_overlay {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] txId(int n) {
    byte[] id = new byte[32];
    id[31] = (byte) n;
    return id;
  }

  @Test
  void aDeleteFailureDuringTruncateLeavesTheStoreFlushable(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK)) {
      store.put(txId(1), 0, new byte[] {1}, 5);
      store.flush(5);
      store.put(txId(2), 0, new byte[] {2}, 6);
      assertEquals(1, store.runCount(), "one run on disk before the reset");
      assertTrue(Files.exists(dir.resolve("run-00000000.dat")), "run-00000000 is the one run");

      // Fail the very first delete step, leaving run-00000000's .dat and .bloom behind.
      AtomicInteger fired = new AtomicInteger();
      try (AutoCloseable hook =
          RollbackUtxoStoreSupport.runAtForTest(
              RollbackUtxoStoreSupport.FaultPoint.AFTER_OLD_RUN_DELETE,
              () -> {
                if (fired.getAndIncrement() == 0) {
                  throw new RollbackUtxoStoreSupport.InjectedFailure("deleteIfExists failed");
                }
              })) {
        store.truncate();
      }

      assertEquals(0, store.runCount(), "the reset still emptied the run set");
      assertEquals(0, store.memtableSize(), "and still cleared the memtable");
      assertEquals(-1, store.highestFlushedSlot(), "and still reset the flushed watermark");
      assertTrue(
          Files.exists(dir.resolve("run-00000000.dat")),
          "the half-deleted run really is still on disk — the wedge's precondition");

      // THE ASSERTION: the overlay keeps working. Before the fix this threw
      // "refusing to replace existing run files for run-00000000".
      store.put(txId(3), 0, new byte[] {3}, 7);
      store.flush(7);
      assertEquals(1, store.runCount(), "a flush after a failed truncate still publishes a run");
      assertArrayEquals(new byte[] {3}, store.get(txId(3), 0).orElseThrow());
      assertTrue(store.get(txId(1), 0).isEmpty(), "and the truncated data stays gone");
    }

    // The orphan left behind is swept the next time the store opens, and the store is intact.
    try (LsmUtxoStore reopened = LsmUtxoStore.open(dir, BPK)) {
      assertArrayEquals(new byte[] {3}, reopened.get(txId(3), 0).orElseThrow());
      assertEquals(1, reopened.runCount());
      assertTrue(
          Files.notExists(dir.resolve("run-00000000.dat")),
          "the next open sweeps the orphan the failed delete left");
    }
  }

  /** {@code nextRunSeq} is the whole mechanism: a clean truncate must not rewind it either. */
  @Test
  void aCleanTruncateDoesNotReuseARunName(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK)) {
      store.put(txId(1), 0, new byte[] {1}, 5);
      store.flush(5);
      assertTrue(Files.exists(dir.resolve("run-00000000.dat")));

      store.truncate();
      store.put(txId(2), 0, new byte[] {2}, 6);
      store.flush(6);

      assertTrue(
          Files.exists(dir.resolve("run-00000001.dat")),
          "the run after a truncate takes the NEXT name, never a reused one (S-LSM-TRUNCATE)");
      assertEquals(1, store.runCount());
      assertArrayEquals(new byte[] {2}, store.get(txId(2), 0).orElseThrow());
    }
  }
}
