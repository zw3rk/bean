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

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link LsmUtxoStore} — the memtable + runs merge engine: reads layer the memtable
 * over runs newest-first, deletes shadow older runs via tombstones, and a flush moves the settled
 * prefix to disk while <b>bounding the memtable</b> (the off-heap UTxO's whole point).
 */
class LsmUtxoStoreTest {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] txId(int n) {
    byte[] id = new byte[32];
    id[0] = (byte) (n >>> 8);
    id[1] = (byte) (n >>> 16);
    id[31] = (byte) n;
    return id;
  }

  /**
   * An 8-byte big-endian value carrying the entry's coin (so a scan can verify value, not just
   * key).
   */
  private static byte[] coinValue(long coin) {
    byte[] v = new byte[8];
    for (int i = 7; i >= 0; i--) {
      v[i] = (byte) coin;
      coin >>>= 8;
    }
    return v;
  }

  private static long decodeCoin(byte[] v) {
    long c = 0;
    for (byte b : v) {
      c = (c << 8) | (b & 0xFF);
    }
    return c;
  }

  /**
   * #156 regression: the FULL {@link LsmUtxoStore#scanLive} (which seeds the σ stake at bootstrap
   * via {@code forEachLiveOutput}) must equal the logical live set after arbitrary
   * put/delete/flush/ compaction — the equivalence the get()-based gate never exercised. A
   * premature tombstone drop or a merge bug resurrects spent UTxOs (or drops live ones), so the
   * bootstrap stake seed over/under- counts non-deterministically with the run/compaction state
   * (the wedge: σ wrong → leadership false-rejects canonical blocks). Driven hard enough (60
   * rounds, fanout-4) to build multiple compaction levels with tombstones at non-oldest levels —
   * exactly where a resurrection would hide.
   */
  @Test
  void scanLiveEqualsTheLiveSetAcrossFlushesAndCompactions(@TempDir Path dir) throws Exception {
    try (var store = LsmUtxoStore.create(dir, BPK)) {
      java.util.Map<Integer, Long> ref = new java.util.HashMap<>(); // id -> coin (the live set)
      java.util.Random rnd = new java.util.Random(42);
      long slot = 0;
      int created = 0;
      for (int round = 0; round < 60; round++) {
        for (int k = 0; k < 25; k++) {
          int id = ++created;
          long coin = 1_000_000L + id;
          store.put(txId(id), 0, coinValue(coin), ++slot);
          ref.put(id, coin);
        }
        java.util.List<Integer> live = new java.util.ArrayList<>(ref.keySet());
        for (int d = 0; d < 8 && !live.isEmpty(); d++) {
          int victim = live.remove(rnd.nextInt(live.size()));
          store.delete(txId(victim), 0, ++slot);
          ref.remove(victim);
        }
        store.flush(slot); // all entries settled (slot ≤ watermark) ⇒ a fresh run each round
        store.compactFully();

        java.util.Map<Integer, Long> scanned = new java.util.HashMap<>();
        store.scanLive(
            (key, value) -> {
              long coin = decodeCoin(value);
              int id = (int) (coin - 1_000_000L); // the value carries the id, layout-independent
              assertNull(
                  scanned.put(id, coin), "scanLive emitted id " + id + " twice (resurrected?)");
            });
        assertEquals(
            ref,
            scanned,
            "round " + round + ": scanLive must equal the live set (no resurrected/dropped UTxOs)");
      }
    }
  }

  @Test
  void mergeMemtableOverRuns(@TempDir Path dir) throws Exception {
    try (var store = LsmUtxoStore.create(dir, BPK)) {
      store.put(txId(1), 0, new byte[] {1}, 10);
      assertArrayEquals(new byte[] {1}, store.get(txId(1), 0).orElseThrow());

      store.flush(10);
      assertEquals(1, store.runCount());
      assertEquals(0, store.memtableSize());
      assertArrayEquals(
          new byte[] {1}, store.get(txId(1), 0).orElseThrow(), "value now lives in a run");

      store.put(txId(2), 0, new byte[] {2}, 11);
      assertArrayEquals(
          new byte[] {2}, store.get(txId(2), 0).orElseThrow(), "newer value from memtable");

      // Delete a key that lives in a run: a memtable tombstone must shadow it.
      store.delete(txId(1), 0, 12);
      assertTrue(store.get(txId(1), 0).isEmpty(), "tombstone in memtable shadows the run");

      store.flush(12);
      assertTrue(
          store.get(txId(1), 0).isEmpty(), "tombstone now in a newer run shadows the older run");
      assertArrayEquals(new byte[] {2}, store.get(txId(2), 0).orElseThrow());
    }
  }

  @Test
  void deleteOfUnflushedCreateLeavesNoTrace(@TempDir Path dir) throws Exception {
    try (var store = LsmUtxoStore.create(dir, BPK)) {
      store.put(txId(5), 0, new byte[] {9}, 20);
      store.delete(txId(5), 0, 21); // present + unflushed ⇒ just removed, no tombstone
      assertTrue(store.get(txId(5), 0).isEmpty());
      assertEquals(0, store.memtableSize());

      assertNull(store.flush(21), "nothing settled to flush");
      assertEquals(0, store.runCount());
      assertTrue(store.get(txId(5), 0).isEmpty());
    }
  }

  @Test
  void flushOnlySettledSlots(@TempDir Path dir) throws Exception {
    try (var store = LsmUtxoStore.create(dir, BPK)) {
      store.put(txId(1), 0, new byte[] {1}, 100);
      assertNull(store.flush(50), "slot 100 is not settled at watermark 50");
      assertEquals(1, store.memtableSize());
      assertEquals(0, store.runCount());
      assertArrayEquals(new byte[] {1}, store.get(txId(1), 0).orElseThrow());
    }
  }

  @Test
  void emptyValueIsPresentThroughFlush(@TempDir Path dir) throws Exception {
    try (var store = LsmUtxoStore.create(dir, BPK)) {
      store.put(txId(1), 0, new byte[0], 1);
      assertArrayEquals(new byte[0], store.get(txId(1), 0).orElseThrow());
      store.flush(1);
      assertArrayEquals(new byte[0], store.get(txId(1), 0).orElseThrow());
    }
  }

  @Test
  void truncateEmptiesTheStoreAndItStillWorks(@TempDir Path dir) throws Exception {
    try (var store = LsmUtxoStore.create(dir, BPK)) {
      store.put(txId(1), 0, new byte[] {1}, 5);
      store.put(txId(2), 0, new byte[] {2}, 6);
      store.flush(6); // a run + an entry still in the memtable
      assertEquals(1, store.runCount());

      store.truncate(); // hard reset (the SnapshotUtxoLsm.reset / rebuild-from-snapshot path)
      assertEquals(0, store.runCount(), "no runs after truncate");
      assertEquals(0, store.memtableSize(), "memtable cleared");
      assertEquals(-1, store.highestFlushedSlot(), "flushed watermark reset");
      assertTrue(store.get(txId(1), 0).isEmpty(), "old data gone");
      assertTrue(store.get(txId(2), 0).isEmpty(), "old data gone");

      // and the emptied store still functions: a fresh put + flush builds a new run.
      store.put(txId(3), 0, new byte[] {3}, 7);
      store.flush(7);
      assertEquals(1, store.runCount());
      assertArrayEquals(new byte[] {3}, store.get(txId(3), 0).orElseThrow());
    }
  }

  /**
   * The load-bearing property: with a sliding settled watermark, the memtable stays bounded to the
   * volatile window no matter how many blocks are processed — values older than the window live in
   * runs, off the heap. This is the engine-level proof of ADR-0022's heap-bound guarantee.
   */
  @Test
  void flushBoundsMemtableAcrossManyBlocks(@TempDir Path dir) throws Exception {
    int blocks = 500;
    int window = 50; // "k" expressed in slots, for the test
    int perBlock = 10;
    try (var store = LsmUtxoStore.create(dir, BPK)) {
      for (int blk = 0; blk < blocks; blk++) {
        long slot = blk;
        for (int j = 0; j < perBlock; j++) {
          store.put(txId(blk * perBlock + j), 0, new byte[] {(byte) blk}, slot);
        }
        store.flush(slot - window); // everything older than the window is settled
      }
      long mt = store.memtableSize();
      assertTrue(mt <= (long) perBlock * (window + 2), "memtable not bounded to the window: " + mt);
      // Despite the bounded heap, every value is still resolvable (oldest lives in the oldest run).
      assertArrayEquals(new byte[] {0}, store.get(txId(0), 0).orElseThrow());
      assertArrayEquals(
          new byte[] {(byte) (blocks - 1)},
          store.get(txId((blocks - 1) * perBlock), 0).orElseThrow());
      assertTrue(store.get(txId(blocks * perBlock + 1), 0).isEmpty());
    }
  }

  @Test
  void sortedBootstrapUsesTheDeclaredCountAndExactBaseFrontier(@TempDir Path dir) throws Exception {
    var entries =
        java.util.List.of(
            UtxoRun.Entry.of(txId(1), 0, new byte[] {1, 2}),
            UtxoRun.Entry.of(txId(2), 3, new byte[] {3, 4}));

    try (LsmUtxoStore store =
        LsmUtxoStore.bootstrapSorted(dir, BPK, entries.iterator(), entries.size(), 500)) {
      assertEquals(500, store.highestFlushedSlot());
      assertEquals(1, store.runCount());
      assertArrayEquals(new byte[] {1, 2}, store.get(txId(1), 0).orElseThrow());
      assertArrayEquals(new byte[] {3, 4}, store.get(txId(2), 3).orElseThrow());
    }
  }

  @Test
  void providerBootstrapAddsNoPublicEngineEntryPoint() {
    assertFalse(
        java.util.Arrays.stream(LsmUtxoStore.class.getDeclaredMethods())
            .anyMatch(
                method ->
                    method.getName().equals("bootstrapSorted")
                        && java.lang.reflect.Modifier.isPublic(method.getModifiers())),
        "the supported facade must not publish UtxoRun.Entry through a new engine method");
  }

  @Test
  void flushCrashPublishesOnlyACompleteOldOrNewGeneration(@TempDir Path temporaryDirectory)
      throws Exception {
    for (RollbackUtxoStoreSupport.FaultPoint fault :
        RollbackUtxoStoreSupport.FaultPoint.lsmFlushPublicationPoints()) {
      Path root = temporaryDirectory.resolve(fault.name().toLowerCase());
      LsmUtxoStore store = LsmUtxoStore.create(root, BPK);
      store.put(txId(1), 0, new byte[] {1}, 1);
      store.flush(1);
      store.put(txId(2), 0, new byte[] {2}, 2);

      try (AutoCloseable ignored = RollbackUtxoStoreSupport.crashAtForTest(fault)) {
        assertThrows(
            RollbackUtxoStoreSupport.InjectedFailure.class, () -> store.flush(2), fault.name());
      }
      store.close();

      try (LsmUtxoStore recovered = LsmUtxoStore.open(root, BPK)) {
        assertArrayEquals(new byte[] {1}, recovered.get(txId(1), 0).orElseThrow(), fault.name());
        boolean newGeneration = recovered.get(txId(2), 0).isPresent();
        boolean ambiguousPublication =
            fault == RollbackUtxoStoreSupport.FaultPoint.MANIFEST_PUBLISH
                || fault == RollbackUtxoStoreSupport.FaultPoint.MANIFEST_DIRECTORY_FSYNC;
        if (fault == RollbackUtxoStoreSupport.FaultPoint.AFTER_MANIFEST_WRITE
            || (ambiguousPublication && newGeneration)) {
          assertArrayEquals(new byte[] {2}, recovered.get(txId(2), 0).orElseThrow(), fault.name());
          assertEquals(2, recovered.runCount(), fault.name());
        } else {
          assertTrue(recovered.get(txId(2), 0).isEmpty(), fault.name());
          assertEquals(1, recovered.runCount(), fault.name());
        }
        if (!ambiguousPublication) {
          assertEquals(
              fault == RollbackUtxoStoreSupport.FaultPoint.AFTER_MANIFEST_WRITE,
              newGeneration,
              "exact generation at " + fault.name());
        }
      }
    }
  }

  @Test
  void compactionCrashAfterCommitKeepsThePublishedRunComplete(@TempDir Path temporaryDirectory)
      throws Exception {
    for (RollbackUtxoStoreSupport.FaultPoint fault :
        java.util.List.of(
            RollbackUtxoStoreSupport.FaultPoint.AFTER_OLD_RUN_DELETE,
            RollbackUtxoStoreSupport.FaultPoint.AFTER_OLD_RUNS_DIRECTORY_FSYNC)) {
      Path root = temporaryDirectory.resolve(fault.name().toLowerCase());
      LsmUtxoStore store = LsmUtxoStore.create(root, BPK, 2);
      store.put(txId(1), 0, new byte[] {1}, 1);
      store.flush(1);
      store.put(txId(2), 0, new byte[] {2}, 2);
      store.flush(2);

      try (AutoCloseable ignored = RollbackUtxoStoreSupport.crashAtForTest(fault)) {
        assertThrows(
            RollbackUtxoStoreSupport.InjectedFailure.class, store::compactOnce, fault.name());
      }
      store.close();

      try (LsmUtxoStore recovered = LsmUtxoStore.open(root, BPK, 2)) {
        assertArrayEquals(new byte[] {1}, recovered.get(txId(1), 0).orElseThrow(), fault.name());
        assertArrayEquals(new byte[] {2}, recovered.get(txId(2), 0).orElseThrow(), fault.name());
        assertEquals(1, recovered.runCount(), fault.name());
      }
    }
  }

  /**
   * T101 (S3-R7-C2) — a manifest whose {@code entryCount} disagrees with the run file's own header
   * count fails closed on open: the tampered manifest is rewritten with a valid checksum (so the
   * manifest decoder accepts it) and {@link LsmUtxoStore#open} must refuse it with a {@link
   * StorageException} naming the disagreement, never serve the mismatched run.
   */
  @Test
  void openRejectsAManifestEntryCountThatDisagreesWithTheRunHeader(@TempDir Path dir)
      throws Exception {
    try (var store = LsmUtxoStore.create(dir, BPK)) {
      store.put(txId(1), 0, coinValue(1_000_001L), 1);
      store.put(txId(2), 0, coinValue(1_000_002L), 2);
      store.put(txId(3), 0, coinValue(1_000_003L), 3);
      store.flush(3);
    }

    Manifest manifest = Manifest.read(dir);
    assertEquals(1, manifest.runs().size(), "one flushed run");
    Manifest.Entry entry = manifest.runs().get(0);
    Manifest tampered =
        new Manifest(
            manifest.nextRunSeq(),
            manifest.highestFlushedSlot(),
            java.util.List.of(
                new Manifest.Entry(
                    entry.name(),
                    entry.level(),
                    entry.minSlot(),
                    entry.maxSlot(),
                    entry.entryCount() + 1)));
    tampered.write(dir);

    StorageException refused =
        assertThrows(
            StorageException.class,
            () -> LsmUtxoStore.open(dir, BPK),
            "a manifest entryCount that disagrees with the run header count must fail closed");
    assertTrue(
        refused.getMessage().contains("disagrees"),
        "the refusal must name the disagreement: " + refused.getMessage());
  }

  /** AD147: an explicit fanout below 2 is refused by every factory; 2 (the minimum) still works. */
  @Test
  void ad147_fanoutBelowTwoIsRefused(@TempDir Path dir) throws Exception {
    for (int bad : new int[] {1, 0, -3}) {
      assertThrows(IllegalArgumentException.class, () -> LsmUtxoStore.create(dir, BPK, bad));
      assertThrows(IllegalArgumentException.class, () -> LsmUtxoStore.open(dir, BPK, bad));
      assertThrows(
          IllegalArgumentException.class,
          () -> LsmUtxoStore.bootstrap(dir, BPK, bad, java.util.Collections.emptyIterator(), 0));
    }
    try (var store = LsmUtxoStore.create(dir, BPK, 2)) { // (+)
      store.put(txId(1), 0, new byte[] {1}, 10);
      store.flush(10);
      store.compactFully(); // terminates
      assertArrayEquals(new byte[] {1}, store.get(txId(1), 0).orElseThrow());
    }
  }
}
