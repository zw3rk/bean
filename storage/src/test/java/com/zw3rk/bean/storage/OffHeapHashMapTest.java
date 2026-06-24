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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The mutable file-backed off-heap hash map / multimap ({@link OffHeapHashMap}). */
final class OffHeapHashMapTest {

  private static byte[] b(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void putThenGet(@TempDir Path dir) throws IOException {
    try (OffHeapHashMap m = OffHeapHashMap.create(dir, 64, 1 << 16)) {
      m.put(b("alice"), b("1"));
      m.put(b("bob"), b("2"));
      assertArrayEquals(b("1"), m.get(b("alice")).orElseThrow());
      assertArrayEquals(b("2"), m.get(b("bob")).orElseThrow());
      assertTrue(m.get(b("carol")).isEmpty());
      assertEquals(2, m.size());
      assertTrue(m.containsKey(b("alice")));
      assertFalse(m.containsKey(b("carol")));
    }
  }

  @Test
  void putReplacesValueAndKeepsCount(@TempDir Path dir) throws IOException {
    try (OffHeapHashMap m = OffHeapHashMap.create(dir, 64, 1 << 16)) {
      m.put(b("k"), b("v1"));
      m.put(b("k"), b("v2"));
      assertArrayEquals(b("v2"), m.get(b("k")).orElseThrow());
      assertEquals(1, m.size(), "replacing a key does not grow the count");
    }
  }

  @Test
  void addBuildsAMultiValueList(@TempDir Path dir) throws IOException {
    try (OffHeapHashMap m = OffHeapHashMap.create(dir, 64, 1 << 16)) {
      m.add(b("addr"), b("ref1"));
      m.add(b("addr"), b("ref2"));
      m.add(b("addr"), b("ref3"));
      List<byte[]> all = m.getAll(b("addr"));
      assertEquals(3, all.size());
      Set<String> values = new HashSet<>();
      all.forEach(v -> values.add(new String(v, StandardCharsets.UTF_8)));
      assertEquals(Set.of("ref1", "ref2", "ref3"), values);
      assertEquals(1, m.size(), "one key, three values");
      assertTrue(m.getAll(b("missing")).isEmpty());
    }
  }

  @Test
  void addStoresTheKeyOnceNotPerValue(@TempDir Path dir) throws IOException {
    try (OffHeapHashMap m = OffHeapHashMap.create(dir, 64, 1 << 20)) {
      byte[] key = new byte[64]; // a large key makes per-value key repetition obvious
      for (int i = 0; i < key.length; i++) {
        key[i] = (byte) 0xAB;
      }
      int n = 500;
      for (int i = 0; i < n; i++) {
        m.add(key, b("v" + i));
      }
      assertEquals(n, m.getAll(key).size(), "every value is retained");
      assertEquals(1, m.size(), "one key");
      // The 64-byte key is stored ONCE (in the head record), not n times (#136): bytesUsed must be
      // far below the would-be-repeated n*(keyLen + key + value-record) size.
      long ifKeyRepeated = (long) n * (4 + key.length + 4 + 4 + 8);
      assertTrue(
          m.bytesUsed() < ifKeyRepeated / 2,
          "key-dedup: bytesUsed " + m.bytesUsed() + " should be well under " + ifKeyRepeated);
    }
  }

  @Test
  void forEachScansEveryRecord(@TempDir Path dir) throws IOException {
    Map<String, String> seen = new HashMap<>();
    try (OffHeapHashMap m = OffHeapHashMap.create(dir, 64, 1 << 16)) {
      m.put(b("a"), b("1"));
      m.put(b("b"), b("2"));
      m.add(b("c"), b("3"));
      m.forEach(
          (k, v) ->
              seen.put(
                  new String(k, StandardCharsets.UTF_8), new String(v, StandardCharsets.UTF_8)));
    }
    assertEquals(Map.of("a", "1", "b", "2", "c", "3"), seen);
  }

  @Test
  void dataArenaGrowsBeyondItsInitialSize(@TempDir Path dir) throws IOException {
    // #146 / ADR-0024: the .dat (record arena) grows on demand too — append-only, so it just remaps
    // the same file larger (no rehash, no data move). A value far larger than the tiny initial
    // arena,
    // then thousands more records, must all succeed (grow) and stay retrievable — never throw.
    try (OffHeapHashMap m = OffHeapHashMap.create(dir, 64, 64)) { // tiny 64-byte data arena
      byte[] big = new byte[4096];
      for (int i = 0; i < big.length; i++) {
        big[i] = (byte) i;
      }
      m.put(b("key"), big);
      assertArrayEquals(
          big, m.get(b("key")).orElseThrow(), "a value bigger than the arena grew it");
      for (int i = 0; i < 5000; i++) {
        m.put(b("k" + i), b("v" + i));
      }
      assertEquals(5001, m.size(), "all records held after the .dat grew");
      assertArrayEquals(
          b("v4999"), m.get(b("k4999")).orElseThrow(), "last record survived the grows");
    }
  }

  @Test
  void holdsManyEntriesWithCollisions(@TempDir Path dir) throws IOException {
    int n = 50_000;
    try (OffHeapHashMap m = OffHeapHashMap.create(dir, n * 2, 16L << 20)) {
      for (int i = 0; i < n; i++) {
        m.put(b("key-" + i), b("val-" + i));
      }
      assertEquals(n, m.size());
      for (int i = 0; i < n; i += 7) {
        assertArrayEquals(b("val-" + i), m.get(b("key-" + i)).orElseThrow(), "key-" + i);
      }
      assertTrue(m.get(b("key-" + n)).isEmpty());
    }
  }

  @Test
  void growsBeyondInitialCapacityKeepingEveryEntry(@TempDir Path dir) throws IOException {
    // #145: a map's initial capacity is a sizing HINT, not a hard cap. Inserting far more keys than
    // the initial 64 slots must GROW the table (double + rehash, ~10 times here), never throw, and
    // every key must survive the rehashes intact.
    int n = 50_000;
    try (OffHeapHashMap m = OffHeapHashMap.create(dir, 64, 8 << 20)) {
      for (int i = 0; i < n; i++) {
        m.put(b("key" + i), b("val" + i));
      }
      assertEquals(n, m.size(), "every distinct key held after the table grew");
      for (int i = 0; i < n; i += 7) {
        assertArrayEquals(
            b("val" + i), m.get(b("key" + i)).orElseThrow(), "key " + i + " survived");
      }
    }
  }

  @Test
  void growPreservesMultimapValueChains(@TempDir Path dir) throws IOException {
    // grow rebuilds the slot table but NOT the .dat — the #136 value-only chains (recPtr into .dat)
    // must stay intact across the rehashes.
    int n = 20_000;
    try (OffHeapHashMap m = OffHeapHashMap.create(dir, 64, 8 << 20)) {
      for (int i = 0; i < n; i++) {
        m.add(b("k" + i), b("a" + i));
        m.add(b("k" + i), b("b" + i)); // a second, chained value for the same key
      }
      assertEquals(n, m.size());
      for (int i = 0; i < n; i += 11) {
        Set<String> vals = new HashSet<>();
        for (byte[] v : m.getAll(b("k" + i))) {
          vals.add(new String(v, StandardCharsets.UTF_8));
        }
        assertEquals(Set.of("a" + i, "b" + i), vals, "both chained values for k" + i + " survived");
      }
    }
  }

  @Test
  void randomAdviseIsTransparentToReadsAndWrites(@TempDir Path dir) throws IOException {
    // #147: every mapping is madvise(MADV_RANDOM)'d (in map(), including on grow) to kill readahead
    // amplification on the random-access index. The advice must be transparent — reads/writes work
    // whether or not the kernel honours it. (The perf effect is measured on the live fold, not
    // here.)
    try (OffHeapHashMap m = OffHeapHashMap.create(dir, 1024, 1 << 20)) {
      for (int i = 0; i < 4000; i++) {
        m.put(b("k" + i), b("v" + i));
      }
      for (int i = 3999; i >= 0; i--) { // read back in reverse (non-sequential) order
        assertArrayEquals(b("v" + i), m.get(b("k" + i)).orElseThrow(), "k" + i);
      }
    }
  }

  @Test
  void slotTableStaysCompact(@TempDir Path dir) throws IOException {
    // Regression guard for the #148 RCA: the slot table must stay COMPACT (16 B/slot). A bigger
    // slot
    // doubles the table, which pushes it past RAM sooner and turns the previously-in-RAM rehashes
    // into DISK-bound stalls — #148's 32-byte slot caused ~30-min rehash freezes mid-fold (the
    // rehash's read of the now-evicted old table page-faulted, and it wrote 2x the data). If you
    // grow
    // the slot, this fails — justify the table-memory cost (and the RAM/rehash impact) first.
    try (OffHeapHashMap m = OffHeapHashMap.create(dir, 1024, 1 << 16)) {
      long tbl = Files.size(dir.resolve("map.tbl"));
      // 32-byte header + capacity(1024) x SLOT_BYTES: 16 B/slot => ~16 KB; a 32-byte slot => ~32
      // KB.
      assertTrue(
          tbl <= 32 + 1024L * 20,
          "slot table is " + tbl + " B for 1024 slots — slot bloated past 16 B? (#148 regression)");
    }
  }

  @Test
  void detectsAVersionMismatchRatherThanMisreadingAnOldFile(@TempDir Path dir) throws IOException {
    // The .tbl header stamps a format VERSION; opening a file with our magic but a DIFFERENT
    // version
    // must fail loudly, not silently misread an older/newer on-disk layout. Simulate a
    // foreign-version
    // file by stamping a different version, then assert create() rejects it.
    Path mapDir = dir.resolve("m");
    try (OffHeapHashMap m = OffHeapHashMap.create(mapDir, 64, 1 << 16)) {
      m.put(b("k"), b("v"));
    }
    try (RandomAccessFile raf = new RandomAccessFile(mapDir.resolve("map.tbl").toFile(), "rw")) {
      raf.seek(4); // the version field (the magic is the first 4 bytes)
      raf.writeInt(99); // stamp a different format version
    }
    StorageException e =
        assertThrows(StorageException.class, () -> OffHeapHashMap.create(mapDir, 64, 1 << 16));
    assertTrue(e.getMessage().contains("format v99"), e.getMessage());
  }
}
