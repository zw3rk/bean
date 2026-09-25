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

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (S-LSM-COMPACT-HEAP): compaction must stream its already-sorted merge to disk, not
 * buffer an index record per key on the heap.
 *
 * <p><b>The defect.</b> {@code compactSegment} built the merged run with {@code UtxoRun.build}, the
 * <em>unsorted</em> constructor, which collects every {@code Rec} (key + offset + length, ~100 B on
 * heap) into an {@code ArrayList} so it can sort them — although {@code mergeIterator} already emits
 * strictly ascending, deduplicated keys and {@code buildSorted} already streams. {@code
 * compactOnce} runs synchronously on the fold path under the store monitor. A from-genesis node has
 * no snapshot base, so the whole live set passes through one bottom-level compaction: ~N × 100 B,
 * over a gigabyte at mainnet scale, allocated in one burst on the fold thread. It is a
 * deterministic OOM cliff, and it repeats identically on every retry.
 *
 * <p><b>The observable</b> is {@link UtxoRun#heapBufferedIndexRecords()}, a process-wide counter of
 * index records the unsorted builder has held on heap. Compaction must add nothing to it. The
 * second half of the test is the one that matters for the live producer: the run compaction
 * produces holds exactly the same entries as before, read back through the public API and again
 * after a reopen — which also proves the patched header count, since {@code UtxoRun.open} rejects
 * an index whose declared count does not fit the file.
 */
final class Regression_s_lsm_compact_heap_compaction_streams_the_sorted_merge {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final int FANOUT = 2;

  private static byte[] txId(int n) {
    byte[] id = new byte[32];
    id[31] = (byte) n;
    id[30] = (byte) (n >> 8);
    return id;
  }

  private static byte[] value(int n) {
    return new byte[] {(byte) n, (byte) (n >> 8), 7};
  }

  @Test
  void compactionBuffersNoIndexRecordsOnHeap(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BPK, FANOUT)) {
      // Two level-0 runs overlapping on keys 10..11 (so the merge really shadows) and one
      // tombstone, so the compaction exercises every branch of mergeIterator.
      for (int n = 0; n < 12; n++) {
        store.put(txId(n), 0, value(n), 5);
      }
      store.flush(5);
      for (int n = 10; n < 20; n++) {
        store.put(txId(n), 0, value(n + 100), 6);
      }
      store.delete(txId(3), 0, 6);
      store.flush(6);
      assertEquals(2, store.runCount(), "two level-0 runs, at the fanout");

      long before = UtxoRun.heapBufferedIndexRecords();
      assertTrue(store.compactOnce(), "the level-0 segment is over-full and compacts");
      long bufferedByCompaction = UtxoRun.heapBufferedIndexRecords() - before;

      assertEquals(
          0L,
          bufferedByCompaction,
          "compaction must stream the already-sorted merge, not materialise an index record per"
              + " key on the fold thread (S-LSM-COMPACT-HEAP)");

      assertEquals(1, store.runCount(), "the two runs merged into one");
      for (int n = 0; n < 20; n++) {
        if (n == 3) {
          assertTrue(store.get(txId(3), 0).isEmpty(), "the deleted key stays deleted");
          continue;
        }
        byte[] expected = n >= 10 ? value(n + 100) : value(n);
        assertArrayEquals(expected, store.get(txId(n), 0).orElseThrow(), "key " + n);
      }
    }

    // The merged run is well-formed on disk: it reopens (which validates the declared record count
    // against the file length) and reads back identically.
    try (LsmUtxoStore reopened = LsmUtxoStore.open(dir, BPK, FANOUT)) {
      assertEquals(1, reopened.runCount());
      int present = 0;
      for (int n = 0; n < 20; n++) {
        if (reopened.get(txId(n), 0).isPresent()) {
          present++;
        }
      }
      assertEquals(19, present, "19 live keys survive the reopen (key 3 was deleted)");
      assertArrayEquals(value(119), reopened.get(txId(19), 0).orElseThrow());
    }
  }

  /**
   * The count-tolerant builder must still reject a stream that is not strictly ascending. That
   * check is the only thing standing between a corrupt merge and a silently misrouted binary
   * search, and the exact-count sibling has it.
   */
  @Test
  void theCountTolerantBuilderStillRejectsAnUnsortedStream(@TempDir Path dir) throws Exception {
    List<UtxoRun.Entry> descending =
        List.of(UtxoRun.Entry.of(txId(5), 0, value(5)), UtxoRun.Entry.of(txId(1), 0, value(1)));
    try (RollbackUtxoStoreSupport.SecureDirectory directory =
        RollbackUtxoStoreSupport.SecureDirectory.open(dir)) {
      StorageException rejected =
          assertThrows(
              StorageException.class,
              () -> UtxoRun.buildSortedUpTo(directory, "run-unsorted", descending.iterator(), 8, BPK));
      assertTrue(
          rejected.getMessage().contains("out of order"),
          "the order check still fires, was: " + rejected.getMessage());
    }
  }

  /** A tolerant build whose stream falls short of the bound patches the header to the truth. */
  @Test
  void theCountTolerantBuilderRecordsTheActualCount(@TempDir Path dir) throws Exception {
    List<UtxoRun.Entry> three =
        List.of(
            UtxoRun.Entry.of(txId(1), 0, value(1)),
            UtxoRun.Entry.of(txId(2), 0, value(2)),
            UtxoRun.Entry.tombstone(txId(3), 0));
    try (RollbackUtxoStoreSupport.SecureDirectory directory =
        RollbackUtxoStoreSupport.SecureDirectory.open(dir)) {
      try (UtxoRun run = UtxoRun.buildSortedUpTo(directory, "run-short", three.iterator(), 1000, BPK)) {
        assertEquals(3, run.size(), "the header count is the drained count, not the bound");
        assertArrayEquals(value(2), ((UtxoLookup.Present) run.get(txId(2), 0)).value());
        assertTrue(run.get(txId(3), 0) instanceof UtxoLookup.Tombstone);
      }
      try (UtxoRun reopened = UtxoRun.open(directory, "run-short")) {
        assertEquals(3, reopened.size(), "and the patched header survives a reopen");
      }
    }
  }
}
