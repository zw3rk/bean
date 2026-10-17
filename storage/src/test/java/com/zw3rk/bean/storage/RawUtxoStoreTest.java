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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link RawUtxoStore} — the off-heap UTxO store: a sorted mmap index over a raw
 * value-byte segment. The store is byte-oriented (no ledger types): keys are {@code (txId[32], ix)}
 * and values are opaque byte strings (the raw Conway TxOut CBOR, kept verbatim so query results
 * stay byte-exact with the node oracle).
 */
class RawUtxoStoreTest {

  private static byte[] txId(int n) {
    byte[] id = new byte[32];
    id[0] = (byte) (n >>> 8);
    id[31] = (byte) n; // vary both ends so byte-order comparison is exercised
    return id;
  }

  private static RawUtxoStore.Entry entry(int n, long ix, byte... value) {
    return new RawUtxoStore.Entry(txId(n), ix, value);
  }

  /** A stable string key for a (txId, ix) pair, for de-duplicating the visited set. */
  private static String keyHex(byte[] txId, long ix) {
    return java.util.HexFormat.of().formatHex(txId) + ":" + ix;
  }

  @Test
  void buildGetRoundTrip(@TempDir Path dir) throws Exception {
    var entries =
        List.of(
            entry(0x0C, 0, (byte) 1, (byte) 2, (byte) 3),
            entry(0x0A, 0, (byte) 0xAA), // out of order on input — the store must sort
            entry(0x0B, 7, (byte) 0, (byte) 0, (byte) 9)); // embedded zeros must not confuse it

    try (var store = RawUtxoStore.build(dir, entries.iterator())) {
      assertEquals(3, store.size());
      assertArrayEquals(new byte[] {(byte) 0xAA}, store.get(txId(0x0A), 0).orElseThrow());
      assertArrayEquals(new byte[] {0, 0, 9}, store.get(txId(0x0B), 7).orElseThrow());
      assertArrayEquals(new byte[] {1, 2, 3}, store.get(txId(0x0C), 0).orElseThrow());
      assertTrue(store.get(txId(0x0B), 0).isEmpty(), "same txId, wrong ix is a different key");
      assertTrue(store.get(txId(0xFF), 0).isEmpty(), "absent key");
      assertTrue(store.contains(txId(0x0A), 0));
      assertFalse(store.contains(txId(0xFF), 0));
    }
  }

  @Test
  void emptyStore(@TempDir Path dir) throws Exception {
    try (var store = RawUtxoStore.build(dir, List.<RawUtxoStore.Entry>of().iterator())) {
      assertEquals(0, store.size());
      assertTrue(store.get(txId(1), 0).isEmpty());
    }
  }

  @Test
  void reopenPersisted(@TempDir Path dir) throws Exception {
    try (var store = RawUtxoStore.build(dir, List.of(entry(5, 0, (byte) 42)).iterator())) {
      assertArrayEquals(new byte[] {42}, store.get(txId(5), 0).orElseThrow());
    }
    // A fresh open() over the same directory mmaps the persisted files — no rebuild.
    try (var store = RawUtxoStore.open(dir)) {
      assertEquals(1, store.size());
      assertArrayEquals(new byte[] {42}, store.get(txId(5), 0).orElseThrow());
    }
  }

  @Test
  void openRejectsANegativeDiskCountBeforeMappingRecords(@TempDir Path dir) throws Exception {
    RawUtxoStore.build(dir, List.of(entry(5, 0, (byte) 42)).iterator()).close();
    Path index = dir.resolve("utxo.idx");
    byte[] encoded = Files.readAllBytes(index);
    ByteBuffer.wrap(encoded).putLong(8, -1L);
    Files.write(index, encoded);

    assertThrows(StorageException.class, () -> RawUtxoStore.open(dir));
  }

  @Test
  void openRejectsAnOverflowingDiskCountBeforeMappingRecords(@TempDir Path dir) throws Exception {
    RawUtxoStore.build(dir, List.of(entry(5, 0, (byte) 42)).iterator()).close();
    Path index = dir.resolve("utxo.idx");
    byte[] encoded = Files.readAllBytes(index);
    ByteBuffer.wrap(encoded).putLong(8, Long.MAX_VALUE);
    Files.write(index, encoded);

    assertThrows(StorageException.class, () -> RawUtxoStore.open(dir));
  }

  @Test
  void checkedDiskArithmeticStillOpensAValidStore(@TempDir Path dir) throws Exception {
    RawUtxoStore.build(dir, List.of(entry(5, 0, (byte) 42)).iterator()).close();

    try (RawUtxoStore reopened = RawUtxoStore.open(dir)) {
      assertEquals(1, reopened.size());
      assertArrayEquals(new byte[] {42}, reopened.get(txId(5), 0).orElseThrow());
    }
  }

  @Test
  void openRejectsLinkedStoreFiles(@TempDir Path root) throws Exception {
    Path source = root.resolve("source");
    try (var ignored = RawUtxoStore.build(source, List.of(entry(5, 0, (byte) 42)).iterator())) {
      // Persist a valid non-empty source store for both link targets.
    }

    for (String linkedChild : List.of("utxo.idx", "utxo.dat")) {
      Path store = Files.createDirectory(root.resolve("linked-" + linkedChild.replace('.', '-')));
      String regularChild = linkedChild.equals("utxo.idx") ? "utxo.dat" : "utxo.idx";
      Files.copy(source.resolve(regularChild), store.resolve(regularChild));
      Files.createSymbolicLink(store.resolve(linkedChild), source.resolve(linkedChild));

      assertThrows(IOException.class, () -> RawUtxoStore.open(store));
    }
  }

  @Test
  void buildRejectsLinkedStoreFilesWithoutTruncatingTargets(@TempDir Path root) throws Exception {
    for (String linkedChild : List.of("utxo.idx", "utxo.dat")) {
      Path fixture = Files.createDirectory(root.resolve("build-" + linkedChild.replace('.', '-')));
      Path store = Files.createDirectory(fixture.resolve("store"));
      Path outside = Files.write(fixture.resolve("outside"), new byte[] {9, 8, 7});
      Files.createSymbolicLink(store.resolve(linkedChild), outside);

      assertThrows(
          IOException.class,
          () -> RawUtxoStore.build(store, List.of(entry(5, 0, (byte) 42)).iterator()));
      assertArrayEquals(new byte[] {9, 8, 7}, Files.readAllBytes(outside));
    }
  }

  @Test
  void manyEntriesBinarySearch(@TempDir Path dir) throws Exception {
    int n = 5000;
    List<RawUtxoStore.Entry> entries = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      // value length varies with i so offset/length bookkeeping is exercised
      byte[] v = new byte[1 + (i % 37)];
      for (int j = 0; j < v.length; j++) {
        v[j] = (byte) (i + j);
      }
      entries.add(new RawUtxoStore.Entry(txId(i), i % 4, v));
    }
    try (var store = RawUtxoStore.build(dir, entries.iterator())) {
      assertEquals(n, store.size());
      for (RawUtxoStore.Entry e : entries) {
        assertArrayEquals(e.value(), store.get(e.txId(), e.ix()).orElseThrow());
      }
      assertTrue(store.get(txId(n + 1), 0).isEmpty());
    }
  }

  @Test
  void forEachVisitsEveryLiveEntry(@TempDir Path dir) throws Exception {
    // The whole-store scan that backs by-address / whole-utxo queries on a genesis (snapshot-less)
    // net: forEach must yield every entry exactly once with the correct (txId, ix, value).
    int n = 500;
    Map<String, byte[]> expected = new HashMap<>();
    List<RawUtxoStore.Entry> entries = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      byte[] v = new byte[1 + (i % 23)];
      for (int j = 0; j < v.length; j++) {
        v[j] = (byte) (i * 7 + j);
      }
      long ix = i % 5;
      entries.add(new RawUtxoStore.Entry(txId(i), ix, v));
      expected.put(keyHex(txId(i), ix), v);
    }
    try (var store = RawUtxoStore.build(dir, entries.iterator())) {
      Map<String, byte[]> seen = new HashMap<>();
      store.forEach(
          (txId, ix, value) -> {
            assertEquals(32, txId.length, "txId is 32 bytes");
            assertTrue(ix >= 0, "ix is non-negative");
            assertNull(seen.put(keyHex(txId, ix), value), "each (txId, ix) visited at most once");
          });
      assertEquals(n, seen.size(), "every entry was visited exactly once");
      for (var e : expected.entrySet()) {
        assertArrayEquals(e.getValue(), seen.get(e.getKey()), "value for " + e.getKey());
      }
    }
  }

  @Test
  void forEachOnAnEmptyStoreVisitsNothing(@TempDir Path dir) throws Exception {
    try (var store = RawUtxoStore.build(dir, List.<RawUtxoStore.Entry>of().iterator())) {
      int[] count = {0};
      store.forEach((txId, ix, value) -> count[0]++);
      assertEquals(0, count[0]);
    }
  }

  @Test
  void valueIsDefensivelyCopied(@TempDir Path dir) throws Exception {
    byte[] mutable = {1, 2, 3};
    try (var store = RawUtxoStore.build(dir, List.of(entry(9, 0, mutable)).iterator())) {
      mutable[0] = 99; // mutate the caller's array after build
      assertArrayEquals(new byte[] {1, 2, 3}, store.get(txId(9), 0).orElseThrow());
      byte[] got = store.get(txId(9), 0).orElseThrow();
      got[0] = 77; // mutate the returned array
      assertArrayEquals(new byte[] {1, 2, 3}, store.get(txId(9), 0).orElseThrow());
    }
  }

  @Test
  void getAndContainsRejectNullNon32ByteTxIdAndNegativeIx(@TempDir Path dir) throws Exception {
    try (var store = RawUtxoStore.build(dir, List.of(entry(1, 0, (byte) 42)).iterator())) {
      assertThrows(IllegalArgumentException.class, () -> store.get(null, 0));
      assertThrows(IllegalArgumentException.class, () -> store.get(new byte[16], 0));
      assertThrows(IllegalArgumentException.class, () -> store.get(new byte[33], 0));
      assertThrows(IllegalArgumentException.class, () -> store.get(txId(1), -1));
      assertThrows(IllegalArgumentException.class, () -> store.contains(null, 0));
      assertThrows(IllegalArgumentException.class, () -> store.contains(new byte[16], 0));
      assertThrows(IllegalArgumentException.class, () -> store.contains(new byte[33], 0));
      assertThrows(IllegalArgumentException.class, () -> store.contains(txId(1), -1));
    }
  }
}
