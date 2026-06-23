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

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Stage 3 tests for {@link LsmUtxoStore}: tiered compaction (contiguous k-way merge, newest-wins,
 * tombstones dropped only at the bottom level), bounded run count, durable manifest reopen, and
 * crash-orphan discard.
 */
class LsmCompactionTest {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] txId(int n) {
    byte[] id = new byte[32];
    id[0] = (byte) (n >>> 8);
    id[1] = (byte) (n >>> 16);
    id[31] = (byte) n;
    return id;
  }

  private static byte[] val(int n) {
    return new byte[] {(byte) n, (byte) (n >>> 8), (byte) (n >>> 16)};
  }

  @Test
  void compactionPreservesAllLiveValues(@TempDir Path dir) throws Exception {
    int n = 60;
    try (var store = LsmUtxoStore.create(dir, BPK, 3)) {
      for (int i = 0; i < n; i++) {
        store.put(txId(i), 0, val(i), i);
        store.flush(i); // one run per key
      }
      assertTrue(store.runCount() >= 20, "many runs before compaction");
      store.compactFully();
      // Run count is now bounded to roughly fanout per level, not one-per-key.
      assertTrue(store.runCount() <= 6, "compaction did not bound run count: " + store.runCount());
      // Levels are non-decreasing newest→oldest (the LSM invariant compaction maintains).
      List<Integer> levels = store.runLevels();
      for (int i = 1; i < levels.size(); i++) {
        assertTrue(levels.get(i) >= levels.get(i - 1), "levels must be non-decreasing: " + levels);
      }
      // Every value survives.
      for (int i = 0; i < n; i++) {
        assertArrayEquals(val(i), store.get(txId(i), 0).orElseThrow(), "lost key " + i);
      }
    }
  }

  @Test
  void tombstoneDroppedAtBottomButKeptAboveOlderRuns(@TempDir Path dir) throws Exception {
    try (var store = LsmUtxoStore.create(dir, BPK, 2)) {
      // Two level-0 runs → compact to a level-1 run holding A and C.
      store.put(txId(1), 0, val(1), 1); // A
      store.flush(1);
      store.put(txId(3), 0, val(3), 2); // C
      store.flush(2);
      assertTrue(store.compactOnce(), "should merge the two L0 runs");
      assertEquals(List.of(1), store.runLevels());

      // Delete A (it lives in the L1 run) and add D, then E — two new level-0 runs above the L1
      // run.
      store.delete(txId(1), 0, 3);
      store.put(txId(4), 0, val(4), 3); // D
      store.flush(3);
      store.put(txId(5), 0, val(5), 4); // E
      store.flush(4);

      // Compacting the two L0 runs is NOT at the bottom (the L1 run is older) → the A tombstone is
      // KEPT, so it keeps shadowing A's value in the older L1 run.
      assertTrue(store.compactOnce());
      assertTrue(store.get(txId(1), 0).isEmpty(), "deleted A must stay deleted (tombstone kept)");
      assertArrayEquals(val(3), store.get(txId(3), 0).orElseThrow());
      assertArrayEquals(val(4), store.get(txId(4), 0).orElseThrow());
      assertArrayEquals(val(5), store.get(txId(5), 0).orElseThrow());

      // Now two level-1 runs → compacting them IS the bottom → the tombstone is dropped, but A
      // stays
      // gone (the value it shadowed is compacted away in the same merge).
      assertTrue(store.compactOnce());
      assertTrue(store.get(txId(1), 0).isEmpty(), "A still gone after the tombstone is dropped");
      assertArrayEquals(val(3), store.get(txId(3), 0).orElseThrow());
    }
  }

  @Test
  void reopenRestoresStateAfterCompaction(@TempDir Path dir) throws Exception {
    int n = 40;
    long expectedFlushed;
    try (var store = LsmUtxoStore.create(dir, BPK, 3)) {
      for (int i = 0; i < n; i++) {
        store.put(txId(i), 0, val(i), i);
        store.flush(i);
      }
      store.delete(txId(7), 0, n);
      store.flush(n);
      store.compactFully();
      expectedFlushed = store.highestFlushedSlot();
    }
    try (var store = LsmUtxoStore.open(dir, BPK, 3)) {
      assertEquals(expectedFlushed, store.highestFlushedSlot());
      for (int i = 0; i < n; i++) {
        if (i == 7) {
          assertTrue(
              store.get(txId(i), 0).isEmpty(), "deleted key 7 must stay deleted across reopen");
        } else {
          assertArrayEquals(
              val(i), store.get(txId(i), 0).orElseThrow(), "lost key " + i + " on reopen");
        }
      }
    }
  }

  @Test
  void openDiscardsOrphanRunFiles(@TempDir Path dir) throws Exception {
    try (var store = LsmUtxoStore.create(dir, BPK, 8)) { // high fanout ⇒ no compaction
      store.put(txId(1), 0, val(1), 1);
      store.flush(1);
    }
    // Simulate a crash that left a half-written/uncommitted run: copy the live run's files to a
    // name
    // the manifest does not reference.
    for (String ext : new String[] {".idx", ".dat", ".bloom"}) {
      Files.copy(dir.resolve("run-00000000" + ext), dir.resolve("run-deadbeef" + ext));
    }
    assertTrue(Files.exists(dir.resolve("run-deadbeef.idx")));

    try (var store = LsmUtxoStore.open(dir, BPK, 8)) {
      assertFalse(
          Files.exists(dir.resolve("run-deadbeef.idx")), "orphan must be discarded on open");
      assertFalse(Files.exists(dir.resolve("run-deadbeef.dat")));
      assertFalse(Files.exists(dir.resolve("run-deadbeef.bloom")));
      assertArrayEquals(val(1), store.get(txId(1), 0).orElseThrow(), "the committed run is intact");
    }
  }

  @Test
  void concurrentReadsDuringCompaction(@TempDir Path dir) throws Exception {
    int n = 80;
    try (var store = LsmUtxoStore.create(dir, BPK, 3)) {
      for (int i = 0; i < n; i++) {
        store.put(txId(i), 0, val(i), i);
        store.flush(i);
      }
      var error = new java.util.concurrent.atomic.AtomicReference<Throwable>();
      var stop = new java.util.concurrent.atomic.AtomicBoolean(false);
      var readers = new java.util.ArrayList<Thread>();
      for (int t = 0; t < 4; t++) {
        Thread reader =
            Thread.ofVirtual()
                .start(
                    () -> {
                      var rnd = new java.util.Random();
                      while (!stop.get()) {
                        int i = rnd.nextInt(n);
                        try {
                          store.get(txId(i), 0).ifPresent(v -> assertArrayEquals(val(i), v));
                        } catch (Throwable th) {
                          error.set(th);
                          return;
                        }
                      }
                    });
        readers.add(reader);
      }
      store.compactFully(); // reclaims runs out from under the readers
      stop.set(true);
      for (Thread r : readers) {
        r.join();
      }
      if (error.get() != null) {
        fail("reader failed during compaction: " + error.get());
      }
      for (int i = 0; i < n; i++) {
        assertArrayEquals(val(i), store.get(txId(i), 0).orElseThrow());
      }
    }
  }
}
