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
package com.zw3rk.bean.index.storage;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.StorageException;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BinaryOperator;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The LSM-backed map engine ({@link LsmSortedStore}) — flush, read-across-runs, compact, reopen.
 */
final class LsmSortedStoreTest {

  @Test
  void sortedStoreTypesAreOwnedByBeanIndex() {
    String ownerPackage = "com.zw3rk.bean.index.storage";
    assertEquals(ownerPackage, IndexSegment.class.getPackageName());
    assertEquals(ownerPackage, LsmSortedStore.class.getPackageName());
    assertEquals(ownerPackage, MergePolicy.class.getPackageName());
    assertEquals(ownerPackage, SortedMemtable.class.getPackageName());
    assertEquals(ownerPackage, SortedMerge.class.getPackageName());
    assertEquals(ownerPackage, SortedRun.class.getPackageName());
  }

  private static byte[] b(String s) {
    return s.getBytes(UTF_8);
  }

  private static String s(byte[] x) {
    return new String(x, UTF_8);
  }

  private static byte[] enc(long v) {
    byte[] x = new byte[8];
    for (int i = 0; i < 8; i++) {
      x[7 - i] = (byte) (v >>> (8 * i));
    }
    return x;
  }

  private static long dec(byte[] x) {
    long v = 0;
    for (byte z : x) {
      v = (v << 8) | (z & 0xFF);
    }
    return v;
  }

  private static final BinaryOperator<byte[]> SUM = (a, c) -> enc(dec(a) + dec(c));
  private static final BinaryOperator<byte[]> MIN = (a, c) -> dec(a) <= dec(c) ? a : c;

  private static byte[] key(int i) {
    return ("key-" + i).getBytes(UTF_8);
  }

  private static Set<String> set(List<byte[]> vs) {
    return vs.stream().map(LsmSortedStoreTest::s).collect(Collectors.toSet());
  }

  @Test
  void putGetAcrossManyFlushes(@TempDir Path dir) throws IOException {
    // A tiny flush budget forces many runs; get must find a key wherever it landed.
    try (LsmSortedStore m =
        LsmSortedStore.create(dir, "matches", new MergePolicy.KeepFirst(), 64, 10)) {
      for (int i = 0; i < 200; i++) {
        m.put(key(i), b("v" + i));
      }
      assertTrue(m.runCount() > 1, "the tiny budget forced flushes: " + m.runCount() + " runs");
      for (int i = 0; i < 200; i += 7) {
        assertArrayEquals(b("v" + i), m.get(key(i)).orElseThrow(), "i=" + i);
      }
      assertTrue(m.get(key(999)).isEmpty());
    }
  }

  @Test
  void addGetAllGathersValuesAcrossRuns(@TempDir Path dir) throws IOException {
    try (LsmSortedStore m =
        LsmSortedStore.create(dir, "byAddr", new MergePolicy.KeepAll(), 1 << 20, 10)) {
      m.add(b("addr"), b("ref1"));
      m.flush();
      m.add(b("addr"), b("ref2"));
      m.flush();
      m.add(b("addr"), b("ref3")); // still in the memtable
      assertEquals(Set.of("ref1", "ref2", "ref3"), set(m.getAll(b("addr"))), "2 runs + memtable");
      assertEquals(List.of(), m.getAll(b("missing")));
    }
  }

  @Test
  void forEachValueStreamsExactKeyAcrossRunsAndMemtable(@TempDir Path dir) throws IOException {
    try (LsmSortedStore m =
        LsmSortedStore.create(dir, "byPolicy", new MergePolicy.KeepAll(), 1 << 20, 10)) {
      m.add(b("policy"), b("ref1"));
      m.add(b("policy-extra"), b("wrong-prefix"));
      m.flush();
      m.add(b("policy"), b("ref2"));
      m.flush();
      m.add(b("policy"), b("ref3"));

      List<String> refs = new ArrayList<>();
      m.forEachValue(b("policy"), value -> refs.add(s(value)));

      assertEquals(List.of("ref3", "ref1", "ref2"), refs, "memtable first, then older runs");
      assertEquals(List.of(), m.getAll(b("missing")));
    }
  }

  @Test
  void forEachEntryWithKeyPrefixStreamsAcrossRunsAndMemtable(@TempDir Path dir)
      throws IOException {
    try (LsmSortedStore m =
        LsmSortedStore.create(dir, "byAsset", new MergePolicy.KeepAll(), 1 << 20, 10)) {
      m.add(b("asset:pool:a"), b("ref1"));
      m.add(b("asset:other"), b("wrong-before"));
      m.add(b("asset:poolish"), b("wrong-after"));
      m.flush();
      m.add(b("asset:pool:b"), b("ref2"));
      m.flush();
      m.add(b("asset:pool:c"), b("ref3"));

      List<String> refs = new ArrayList<>();
      m.forEachEntryWithKeyPrefix(
          b("asset:pool:"), (key, value) -> refs.add(s(key) + "=" + s(value)));

      assertEquals(
          List.of("asset:pool:c=ref3", "asset:pool:a=ref1", "asset:pool:b=ref2"),
          refs,
          "memtable first, then older runs, with only matching prefixed keys");
    }
  }

  @Test
  void forEachValueBySortedKeysStreamsRequestedKeysInKeyOrder(@TempDir Path dir)
      throws IOException {
    try (LsmSortedStore m =
        LsmSortedStore.create(dir, "matches", new MergePolicy.KeepFirst(), 1 << 20, 10)) {
      m.put(b("a"), b("ref-a"));
      m.put(b("b"), b("ref-b"));
      m.flush();
      m.put(b("c"), b("ref-c"));
      m.flush();
      m.put(b("d"), b("ref-d"));

      List<String> refs = new ArrayList<>();
      m.forEachValueBySortedKeys(
          List.of(b("c"), b("missing"), b("a"), b("c"), b("d")),
          (key, value) -> refs.add(s(key) + "=" + s(value)));

      assertEquals(
          List.of("d=ref-d", "a=ref-a", "c=ref-c"),
          refs,
          "memtable first, then sorted exact-key values from older runs");
    }
  }

  @Test
  void accumulatorGetSumsPartialsAcrossRuns(@TempDir Path dir) throws IOException {
    try (LsmSortedStore m =
        LsmSortedStore.create(dir, "supply", new MergePolicy.Accumulate(SUM), 1 << 20, 10)) {
      m.merge(b("asset"), enc(5));
      m.flush(); // run: asset=5
      m.merge(b("asset"), enc(3));
      m.flush(); // run: asset=3
      m.merge(b("asset"), enc(2)); // memtable: asset=2
      assertEquals(10, dec(m.get(b("asset")).orElseThrow()), "5 + 3 + 2 across 2 runs + memtable");
    }
  }

  @Test
  void accumulatorMinAcrossRuns(@TempDir Path dir) throws IOException {
    try (LsmSortedStore m =
        LsmSortedStore.create(dir, "firstMint", new MergePolicy.Accumulate(MIN), 1 << 20, 10)) {
      m.merge(b("asset"), enc(100));
      m.flush();
      m.merge(b("asset"), enc(40));
      m.flush();
      m.merge(b("asset"), enc(70));
      assertEquals(40, dec(m.get(b("asset")).orElseThrow()), "min across runs + memtable");
    }
  }

  @Test
  void compactCollapsesRunsToOneKeepingEveryQuery(@TempDir Path dir) throws IOException {
    try (LsmSortedStore m =
        LsmSortedStore.create(dir, "matches", new MergePolicy.KeepFirst(), 64, 10)) {
      for (int i = 0; i < 200; i++) {
        m.put(key(i), b("v" + i));
      }
      assertTrue(m.runCount() > 1);
      m.compact();
      assertEquals(1, m.runCount(), "compaction collapses to a single run");
      for (int i = 0; i < 200; i += 7) {
        assertArrayEquals(b("v" + i), m.get(key(i)).orElseThrow(), "i=" + i + " after compaction");
      }
    }
  }

  @Test
  void reopenAfterCloseServesTheBuiltIndex(@TempDir Path dir) throws IOException {
    try (LsmSortedStore m =
        LsmSortedStore.create(dir, "matches", new MergePolicy.KeepFirst(), 64, 10)) {
      for (int i = 0; i < 100; i++) {
        m.put(key(i), b("v" + i));
      }
      m.compact();
    } // close persists the manifest
    try (LsmSortedStore m = LsmSortedStore.open(dir, "matches", new MergePolicy.KeepFirst(), 10)) {
      for (int i = 0; i < 100; i += 11) {
        assertArrayEquals(b("v" + i), m.get(key(i)).orElseThrow(), "reopened i=" + i);
      }
      assertTrue(m.get(key(500)).isEmpty());
    }
  }

  @Test
  void mergeOnANonAccumulateStoreFailsLoudly(@TempDir Path dir) throws IOException {
    try (LsmSortedStore m =
        LsmSortedStore.create(dir, "byAddr", new MergePolicy.KeepAll(), 1 << 20, 10)) {
      assertThrows(StorageException.class, () -> m.merge(b("k"), b("v")));
    }
  }

  @Test
  void distinctKeyCountDedupsAcrossRunsAndMultivalues(@TempDir Path dir) throws IOException {
    // size() counts value records; distinctKeyCount() counts keys (for the memory report). A
    // multimap key with several values, recurring across runs, is one distinct key.
    try (LsmSortedStore m =
        LsmSortedStore.create(dir, "byAddr", new MergePolicy.KeepAll(), 1 << 20, 10)) {
      m.add(b("a"), b("r1"));
      m.add(b("a"), b("r2"));
      m.flush(); // run 0: a→{r1,r2}
      m.add(b("a"), b("r3")); // "a" again, now also in the memtable
      m.add(b("b"), b("r4"));
      assertEquals(2, m.distinctKeyCount(), "distinct keys a,b across run + memtable");
      assertEquals(4, m.size(), "four value records total");
    }
  }

  @Test
  void entriesScansPolicyReducedRowsInSortedOrder(@TempDir Path dir) throws IOException {
    try (LsmSortedStore m =
        LsmSortedStore.create(dir, "holders", new MergePolicy.KeepFirst(), 32, 10)) {
      m.put(b("b"), b("2"));
      m.put(b("a"), b("1"));
      m.flush();
      m.put(b("c"), b("3"));
      m.put(b("a"), b("1"));

      List<String> rows = new ArrayList<>();
      m.entries().forEachRemaining(e -> rows.add(s(e.key()) + "=" + s(e.value())));

      assertEquals(List.of("a=1", "b=2", "c=3"), rows);
    }
  }
}
