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
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link UtxoRun} — one immutable, bloom-fronted, tombstone-aware LSM run.
 * Generalises {@link RawUtxoStore}: a lookup is now 3-state ({@link UtxoLookup.Present} / {@code
 * Tombstone} / {@code Absent}) so the engine can stop searching older runs at a deletion marker.
 */
class UtxoRunTest {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] txId(int n) {
    byte[] id = new byte[32];
    id[0] = (byte) (n >>> 8);
    id[31] = (byte) n;
    return id;
  }

  private static byte[] value(UtxoLookup l) {
    return ((UtxoLookup.Present) l).value();
  }

  @Test
  void presentTombstoneAbsent(@TempDir Path dir) throws Exception {
    var entries =
        List.of(
            UtxoRun.Entry.of(txId(0x0C), 0, new byte[] {1, 2, 3}),
            UtxoRun.Entry.of(txId(0x0A), 0, new byte[] {(byte) 0xAA}), // out of order on input
            UtxoRun.Entry.tombstone(txId(0x0B), 7)); // a deletion marker

    try (var run = UtxoRun.build(dir, "run-0001", entries.iterator(), BPK)) {
      assertEquals(3, run.size());
      assertArrayEquals(new byte[] {(byte) 0xAA}, value(run.get(txId(0x0A), 0)));
      assertArrayEquals(new byte[] {1, 2, 3}, value(run.get(txId(0x0C), 0)));
      assertInstanceOf(UtxoLookup.Tombstone.class, run.get(txId(0x0B), 7));
      assertInstanceOf(UtxoLookup.Absent.class, run.get(txId(0x0B), 0), "same txId, wrong ix");
      assertInstanceOf(UtxoLookup.Absent.class, run.get(txId(0xFF), 0), "never inserted");
      assertTrue(run.containsValue(txId(0x0A), 0));
      assertFalse(run.containsValue(txId(0x0B), 7), "a tombstone is not a present value");
    }
  }

  @Test
  void emptyRun(@TempDir Path dir) throws Exception {
    try (var run = UtxoRun.build(dir, "run-empty", List.<UtxoRun.Entry>of().iterator(), BPK)) {
      assertEquals(0, run.size());
      assertInstanceOf(UtxoLookup.Absent.class, run.get(txId(1), 0));
    }
  }

  @Test
  void allTombstonesHasNoDataFile(@TempDir Path dir) throws Exception {
    var entries = List.of(UtxoRun.Entry.tombstone(txId(1), 0), UtxoRun.Entry.tombstone(txId(2), 5));
    try (var run = UtxoRun.build(dir, "run-tomb", entries.iterator(), BPK)) {
      assertEquals(2, run.size());
      assertInstanceOf(UtxoLookup.Tombstone.class, run.get(txId(1), 0));
      assertInstanceOf(UtxoLookup.Tombstone.class, run.get(txId(2), 5));
    }
  }

  @Test
  void emptyValueIsPresentNotTombstone(@TempDir Path dir) throws Exception {
    var entries = List.of(UtxoRun.Entry.of(txId(3), 0, new byte[0]));
    try (var run = UtxoRun.build(dir, "run-emptyval", entries.iterator(), BPK)) {
      UtxoLookup l = run.get(txId(3), 0);
      assertInstanceOf(UtxoLookup.Present.class, l);
      assertArrayEquals(new byte[0], value(l));
    }
  }

  @Test
  void reopenPersisted(@TempDir Path dir) throws Exception {
    try (var run =
        UtxoRun.build(
            dir, "r", List.of(UtxoRun.Entry.of(txId(5), 0, new byte[] {42})).iterator(), BPK)) {
      assertArrayEquals(new byte[] {42}, value(run.get(txId(5), 0)));
    }
    try (var run = UtxoRun.open(dir, "r")) {
      assertEquals(1, run.size());
      assertArrayEquals(new byte[] {42}, value(run.get(txId(5), 0)));
    }
  }

  @Test
  void manyEntriesBinarySearch(@TempDir Path dir) throws Exception {
    int n = 5000;
    List<UtxoRun.Entry> entries = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      if (i % 11 == 0) {
        entries.add(UtxoRun.Entry.tombstone(txId(i), i % 4));
      } else {
        byte[] v = new byte[1 + (i % 37)];
        for (int j = 0; j < v.length; j++) {
          v[j] = (byte) (i + j);
        }
        entries.add(UtxoRun.Entry.of(txId(i), i % 4, v));
      }
    }
    try (var run = UtxoRun.build(dir, "big", entries.iterator(), BPK)) {
      assertEquals(n, run.size());
      for (int i = 0; i < n; i++) {
        UtxoLookup l = run.get(txId(i), i % 4);
        if (i % 11 == 0) {
          assertInstanceOf(UtxoLookup.Tombstone.class, l, "i=" + i);
        } else {
          assertInstanceOf(UtxoLookup.Present.class, l, "i=" + i);
        }
      }
      assertInstanceOf(UtxoLookup.Absent.class, run.get(txId(n + 1), 0));
    }
  }

  @Test
  void valueIsDefensivelyCopied(@TempDir Path dir) throws Exception {
    byte[] mutable = {1, 2, 3};
    try (var run =
        UtxoRun.build(dir, "r", List.of(UtxoRun.Entry.of(txId(9), 0, mutable)).iterator(), BPK)) {
      mutable[0] = 99; // mutate the caller's array after build
      assertArrayEquals(new byte[] {1, 2, 3}, value(run.get(txId(9), 0)));
      byte[] got = value(run.get(txId(9), 0));
      got[0] = 77; // mutate the returned array
      assertArrayEquals(new byte[] {1, 2, 3}, value(run.get(txId(9), 0)));
    }
  }

  @Test
  void sortedKnownCountBuildStreamsAndPreservesExactBytes(@TempDir Path dir) throws Exception {
    List<UtxoRun.Entry> entries =
        List.of(
            UtxoRun.Entry.of(txId(1), 0, new byte[] {1, 2, 3}),
            UtxoRun.Entry.tombstone(txId(2), 0),
            UtxoRun.Entry.of(txId(3), 7, new byte[] {4, 5}));

    try (UtxoRun run =
        UtxoRun.buildSorted(dir, "sorted", entries.iterator(), entries.size(), BPK)) {
      assertEquals(3, run.size());
      assertArrayEquals(new byte[] {1, 2, 3}, value(run.get(txId(1), 0)));
      assertInstanceOf(UtxoLookup.Tombstone.class, run.get(txId(2), 0));
      assertArrayEquals(new byte[] {4, 5}, value(run.get(txId(3), 7)));
    }
  }

  @Test
  void sortedKnownCountBuildRejectsOrderDuplicatesAndCountMismatch(@TempDir Path dir) {
    UtxoRun.Entry first = UtxoRun.Entry.of(txId(1), 0, new byte[] {1});
    UtxoRun.Entry second = UtxoRun.Entry.of(txId(2), 0, new byte[] {2});

    assertThrows(
        StorageException.class,
        () -> UtxoRun.buildSorted(dir, "unsorted", List.of(second, first).iterator(), 2, BPK));
    assertThrows(
        StorageException.class,
        () -> UtxoRun.buildSorted(dir, "duplicate", List.of(first, first).iterator(), 2, BPK));
    assertThrows(
        StorageException.class,
        () -> UtxoRun.buildSorted(dir, "short", List.of(first).iterator(), 2, BPK));
    assertThrows(
        StorageException.class,
        () -> UtxoRun.buildSorted(dir, "long", List.of(first, second).iterator(), 1, BPK));
  }

  @Test
  void sortedKnownCountBuildNeverOverwritesExistingRunFiles(@TempDir Path dir) throws Exception {
    Path existing = dir.resolve("same.idx");
    java.nio.file.Files.createDirectories(dir);
    java.nio.file.Files.writeString(existing, "sentinel");

    assertThrows(
        StorageException.class,
        () ->
            UtxoRun.buildSorted(
                dir,
                "same",
                List.of(UtxoRun.Entry.of(txId(1), 0, new byte[] {1})).iterator(),
                1,
                BPK));
    assertEquals("sentinel", java.nio.file.Files.readString(existing));
    assertFalse(java.nio.file.Files.exists(dir.resolve("same.dat")));
    assertFalse(java.nio.file.Files.exists(dir.resolve("same.bloom")));
  }

  @Test
  void openRejectsBadHeader(@TempDir Path dir) throws Exception {
    UtxoRun.build(dir, "r", List.of(UtxoRun.Entry.of(txId(1), 0, new byte[] {1})).iterator(), BPK)
        .close();
    // Corrupt the index magic.
    Path idx = dir.resolve("r.idx");
    byte[] bytes = java.nio.file.Files.readAllBytes(idx);
    bytes[0] ^= 0xFF;
    java.nio.file.Files.write(idx, bytes);
    assertThrows(StorageException.class, () -> UtxoRun.open(dir, "r"));
  }

  @Test
  void aParseValidCorruptBloomCannotHideAValueOrTombstone(@TempDir Path dir) throws Exception {
    UtxoRun.build(
            dir,
            "r",
            List.of(
                    UtxoRun.Entry.of(txId(1), 0, new byte[] {42}),
                    UtxoRun.Entry.tombstone(txId(2), 0))
                .iterator(),
            BPK)
        .close();
    Path bloom = dir.resolve("r.bloom");
    byte[] bytes = java.nio.file.Files.readAllBytes(bloom);
    java.util.Arrays.fill(bytes, BloomFilter.HEADER_BYTES, bytes.length, (byte) 0);
    java.nio.file.Files.write(bloom, bytes);

    try (UtxoRun run = UtxoRun.open(dir, "r")) {
      assertArrayEquals(new byte[] {42}, value(run.get(txId(1), 0)));
      assertInstanceOf(UtxoLookup.Tombstone.class, run.get(txId(2), 0));
    }
  }

  @Test
  void aParseValidCorruptBloomDoesNotInventAnAbsentKey(@TempDir Path dir) throws Exception {
    UtxoRun.build(dir, "r", List.of(UtxoRun.Entry.of(txId(1), 0, new byte[] {42})).iterator(), BPK)
        .close();
    Path bloom = dir.resolve("r.bloom");
    byte[] bytes = java.nio.file.Files.readAllBytes(bloom);
    java.util.Arrays.fill(bytes, BloomFilter.HEADER_BYTES, bytes.length, (byte) 0);
    java.nio.file.Files.write(bloom, bytes);

    try (UtxoRun run = UtxoRun.open(dir, "r")) {
      assertInstanceOf(UtxoLookup.Absent.class, run.get(txId(99), 0));
    }
  }

  @Test
  void pathAndSecureDirectoryBuildersPublishIdenticalRunBytes(@TempDir Path root) throws Exception {
    Path pathRoot = root.resolve("path");
    Path secureRoot = root.resolve("secure");
    java.nio.file.Files.createDirectories(secureRoot);
    List<UtxoRun.Entry> entries =
        List.of(
            UtxoRun.Entry.of(txId(3), 2, new byte[] {3, 4, 5}),
            UtxoRun.Entry.tombstone(txId(1), 0),
            UtxoRun.Entry.of(txId(2), 1, new byte[0]));

    try (UtxoRun ignored = UtxoRun.build(pathRoot, "run", entries.iterator(), BPK);
        RollbackUtxoStoreSupport.SecureDirectory directory =
            RollbackUtxoStoreSupport.SecureDirectory.open(secureRoot);
        UtxoRun alsoIgnored = UtxoRun.build(directory, "run", entries.iterator(), BPK)) {
      for (String suffix : List.of(".idx", ".dat", ".bloom")) {
        assertArrayEquals(
            java.nio.file.Files.readAllBytes(pathRoot.resolve("run" + suffix)),
            java.nio.file.Files.readAllBytes(secureRoot.resolve("run" + suffix)),
            suffix);
      }
    }
  }

  @Test
  void keyRejectsNullNon32ByteTxIdAndNegativeIx() {
    assertThrows(IllegalArgumentException.class, () -> UtxoRun.key(null, 0));
    assertThrows(IllegalArgumentException.class, () -> UtxoRun.key(new byte[31], 0));
    assertThrows(IllegalArgumentException.class, () -> UtxoRun.key(new byte[33], 0));
    assertThrows(IllegalArgumentException.class, () -> UtxoRun.key(new byte[32], -1));
  }

  @Test
  void manifestReadRejectsSymbolicLink(@TempDir Path dir) throws Exception {
    Path target = java.nio.file.Files.write(dir.resolve("real-manifest"), new byte[] {1, 2, 3});
    Path storeDir = java.nio.file.Files.createDirectories(dir.resolve("store"));
    java.nio.file.Files.createSymbolicLink(storeDir.resolve(Manifest.FILE), target);
    assertThrows(StorageException.class, () -> Manifest.read(storeDir));
  }
}
