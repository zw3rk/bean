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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The open-time index sizing: {@code openAndScanSegments} (and the index-sidecar fast open) used
 * to populate default-sized {@code ConcurrentHashMap}s with a redundant {@code containsKey} probe
 * before every {@code put}, so a mainnet-size open spent ~24 minutes rehashing 13.5M entries
 * (JFR: {@code transfer} 36.7%, {@code get} 22.8%, {@code addCount} 11.4%). The maps are now sized
 * once from the open estimate before the first put, and each entry costs a single put per map.
 *
 * <p>All timing here is printed, never asserted: wall-clock assertions are flaky by construction.
 * The JUnit assertions pin only deterministic behaviour (capacity math, entry-count estimates, and
 * reopened-store equality across the sidecar and scan paths).
 */
final class ImmutableDbOpenPresizeTest {

  private static final int BLOCKS = 2_000;

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[28] = (byte) (b >> 24);
    h[29] = (byte) (b >> 16);
    h[30] = (byte) (b >> 8);
    h[31] = (byte) b;
    return h;
  }

  private static void appendBlocks(ImmutableDb db, int count) {
    for (int b = 0; b < count; b++) {
      db.append(b, b, hash(b), new byte[] {(byte) b}, new byte[] {(byte) (b + 1)}, false);
    }
    db.sync();
  }

  @Test
  void mapCapacityFloorsAndClamps() {
    assertEquals(16, ImmutableDb.initialMapCapacity(0));
    assertEquals(16, ImmutableDb.initialMapCapacity(-1));
    assertEquals(16, ImmutableDb.initialMapCapacity(16));
    assertEquals(17, ImmutableDb.initialMapCapacity(17));
    // A mainnet-size open passes its entry count straight through: ConcurrentHashMap budgets
    // the 0.75 load factor itself, so this must already cover every entry with zero resizes.
    assertEquals(13_500_000, ImmutableDb.initialMapCapacity(13_500_000));
    assertEquals(1 << 30, ImmutableDb.initialMapCapacity(Long.MAX_VALUE));
  }

  @Test
  void estimateFloorsOnMissingOrEmptyStore(@TempDir Path dir) {
    assertEquals(16, ImmutableDb.estimateOpenEntryCount(dir.resolve("absent"), false, 1_000));
    assertEquals(16, ImmutableDb.estimateOpenEntryCount(dir, false, Long.MAX_VALUE));
  }

  @Test
  void estimateIsExactWithSidecarAndBoundedWithout(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store, new SealPolicy(4_096, 0, 0))) {
      appendBlocks(db, BLOCKS);
    }
    // Sidecar present: the exact record count, however many segments hold them.
    assertEquals(BLOCKS, ImmutableDb.estimateOpenEntryCount(store, false, Long.MAX_VALUE));
    // A bounded diagnostic open never sizes for more than its bound.
    assertEquals(100, ImmutableDb.estimateOpenEntryCount(store, false, 100));

    Files.delete(store.resolve("index"));
    long bytes = 0;
    try (var stream = Files.newDirectoryStream(store, "seg-*.dat")) {
      for (Path seg : stream) {
        bytes += Files.size(seg);
      }
    }
    long expected = Math.max(16, bytes / 1_024);
    assertTrue(bytes > 0, "expected segment bytes to size from");
    assertEquals(expected, ImmutableDb.estimateOpenEntryCount(store, false, Long.MAX_VALUE));
  }

  @Test
  void fallbackEstimateIsCappedWhileSidecarStaysExact(@TempDir Path dir) throws Exception {
    // A missing sidecar (crash/OOM/torn sidecar/INDEX_VERSION bump) sizes from segment bytes:
    // a 3 GiB segment decodes to ~3M records at 1024 bytes/record — without the cap that pins
    // ~4 GiB across byHash + byNumber and OOMs an -Xmx3g producer at startup. The sparse file
    // allocates no blocks; only its size is read.
    Path store = dir.resolve("immutable");
    java.nio.file.Files.createDirectories(store);
    Path seg = store.resolve("seg-00000000.dat");
    // setLength (not FileChannel.truncate, which only shrinks): extends sparsely, so the 3 GiB
    // file allocates no blocks; only its size is read.
    try (java.io.RandomAccessFile sparse = new java.io.RandomAccessFile(seg.toFile(), "rw")) {
      sparse.setLength(3L << 30);
    }
    assertEquals(
        1 << 20,
        ImmutableDb.estimateOpenEntryCount(store, false, Long.MAX_VALUE),
        "the non-sidecar fallback must never size past 1M entries");
    assertEquals(
        100,
        ImmutableDb.estimateOpenEntryCount(store, false, 100),
        "the bounded diagnostic cap still applies below the fallback cap");

    // The exact sidecar count is NOT capped: a forged sidecar claiming 5M records passes through
    // (bounded only by maxBlocks), so a real large store still opens with zero resizes.
    try (java.io.DataOutputStream out =
        new java.io.DataOutputStream(
            new java.io.BufferedOutputStream(java.nio.file.Files.newOutputStream(seg)))) {
      out.write(new byte[16]); // keep the segment file present but tiny for the sidecar case
    }
    try (java.io.DataOutputStream out =
        new java.io.DataOutputStream(
            new java.io.BufferedOutputStream(
                java.nio.file.Files.newOutputStream(store.resolve("index"))))) {
      out.writeInt(0x42454932); // INDEX_MAGIC "BEI2"
      out.writeInt(2); // INDEX_VERSION
      out.writeInt(1); // one segment
      out.writeInt(0); // id
      out.writeLong(0); // firstBlock
      out.writeLong(4_999_999); // lastBlock
      out.writeLong(0); // firstSlot
      out.writeLong(0); // lastSlot
      out.writeLong(16); // byteLen
      out.writeLong(5_000_000); // count: past the 1M fallback cap
    }
    assertEquals(
        5_000_000,
        ImmutableDb.estimateOpenEntryCount(store, false, Long.MAX_VALUE),
        "the exact sidecar count must pass through uncapped");
  }

  @Test
  void reopenedStoreIsIdenticalViaSidecarAndScan(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    List<byte[]> hashes = new ArrayList<>(BLOCKS);
    try (ImmutableDb db = new ImmutableDb(store, new SealPolicy(4_096, 0, 0))) {
      appendBlocks(db, BLOCKS);
      for (int b = 0; b < BLOCKS; b++) {
        hashes.add(hash(b));
      }
      assertEquals(BLOCKS, db.size());
      assertEquals(BLOCKS - 1, db.tipNumberOrElse(-1));
    }

    // Fast open: sidecar present, entry count exact, maps pre-sized.
    try (ImmutableDb reopened = new ImmutableDb(store, new SealPolicy(4_096, 0, 0))) {
      assertReopened(reopened, hashes);
    }

    // Slow open: sidecar deleted, full segment scan, maps sized from segment bytes.
    Files.delete(store.resolve("index"));
    try (ImmutableDb rescanned = new ImmutableDb(store, new SealPolicy(4_096, 0, 0))) {
      assertReopened(rescanned, hashes);
    }

    // Bounded read-only open over the scan path.
    try (ImmutableDb readOnly = ImmutableDb.openReadOnly(store, BLOCKS)) {
      assertReopened(readOnly, hashes);
    }
  }

  private static void assertReopened(ImmutableDb db, List<byte[]> hashes) {
    assertEquals(BLOCKS, db.size());
    assertEquals(BLOCKS - 1, db.tipNumberOrElse(-1));
    assertEquals(0, db.firstNumber().orElse(-1L));
    // Spot-check both indices (by-hash and by-number) across segment boundaries.
    for (int b : new int[] {0, 1, BLOCKS / 2, BLOCKS - 2, BLOCKS - 1}) {
      byte[] h = hashes.get(b);
      assertTrue(db.get(h).isPresent(), "missing block " + b + " by hash");
      assertTrue(db.atNumber(b).isPresent(), "missing block " + b + " by number");
      assertEquals(b, db.get(h).orElseThrow().blockNo());
      assertEquals(b, db.atNumber(b).orElseThrow().blockNo());
    }
  }

  /**
   * Synthetic before/after for the open's per-entry map work: 300k distinct 32-byte keys through
   * the old pattern (default-sized maps, {@code containsKey} probe before each {@code put}) versus
   * the new one (maps sized for the entry count, single {@code put}). Prints both timings and the
   * speedup; asserts only that both maps hold every entry.
   */
  @Test
  void syntheticMapBulkLoadBeforeAfter() {
    int entries = 300_000;
    List<byte[]> keys = new ArrayList<>(entries);
    for (int i = 0; i < entries; i++) {
      keys.add(hash(i));
    }

    long beforeNs = System.nanoTime();
    ConcurrentHashMap<HashKey, Integer> beforeHash = new ConcurrentHashMap<>();
    ConcurrentHashMap<Long, Integer> beforeNumber = new ConcurrentHashMap<>();
    for (int i = 0; i < entries; i++) {
      HashKey k = new HashKey(keys.get(i));
      if (!beforeHash.containsKey(k)) {
        beforeHash.put(k, i);
      }
      if (!beforeNumber.containsKey((long) i)) {
        beforeNumber.put((long) i, i);
      }
    }
    double beforeMs = (System.nanoTime() - beforeNs) / 1_000_000.0;

    long afterNs = System.nanoTime();
    int capacity = ImmutableDb.initialMapCapacity(entries);
    ConcurrentHashMap<HashKey, Integer> afterHash = new ConcurrentHashMap<>(capacity);
    ConcurrentHashMap<Long, Integer> afterNumber = new ConcurrentHashMap<>(capacity);
    for (int i = 0; i < entries; i++) {
      afterHash.put(new HashKey(keys.get(i)), i);
      afterNumber.put((long) i, i);
    }
    double afterMs = (System.nanoTime() - afterNs) / 1_000_000.0;

    assertEquals(entries, beforeHash.size());
    assertEquals(entries, beforeNumber.size());
    assertEquals(entries, afterHash.size());
    assertEquals(entries, afterNumber.size());

    System.out.printf(
        "ImmutableDb open bulk-load: before=%.1f ms after=%.1f ms speedup=%.2fx (%d entries)%n",
        beforeMs, afterMs, beforeMs / Math.max(afterMs, 1e-9), entries);
  }

  /**
   * Store-level reopen timing (printed, not asserted): build once, then time the sidecar open and
   * the full-scan open over the same records.
   */
  @Test
  void syntheticStoreReopenBeforeAfter(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(store, new SealPolicy(4_096, 0, 0))) {
      appendBlocks(db, BLOCKS);
    }

    long sidecarNs = System.nanoTime();
    try (ImmutableDb reopened = new ImmutableDb(store, new SealPolicy(4_096, 0, 0))) {
      assertEquals(BLOCKS, reopened.size());
    }
    double sidecarMs = (System.nanoTime() - sidecarNs) / 1_000_000.0;

    Files.delete(store.resolve("index"));
    long scanNs = System.nanoTime();
    try (ImmutableDb rescanned = new ImmutableDb(store, new SealPolicy(4_096, 0, 0))) {
      assertEquals(BLOCKS, rescanned.size());
    }
    double scanMs = (System.nanoTime() - scanNs) / 1_000_000.0;

    System.out.printf(
        "ImmutableDb reopen (%d blocks): sidecar=%.1f ms scan=%.1f ms%n",
        BLOCKS, sidecarMs, scanMs);
  }
}
