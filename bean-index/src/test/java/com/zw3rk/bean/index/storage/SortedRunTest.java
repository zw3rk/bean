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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link SortedRun} — the immutable, variable-length-key sorted run (SSTable) that backs the
 * analytics-index LSM (ADR-0025). Unlike {@link UtxoRun} (fixed 40-byte {@code txId‖ix} keys), keys
 * here are arbitrary {@code byte[]} (addresses, assets, hashes — all different lengths) and a key
 * may repeat (a multimap stores {@code address → ref*} as duplicate-key entries).
 */
final class SortedRunTest {

  private static byte[] b(String s) {
    return s.getBytes(UTF_8);
  }

  private static SortedRun.Entry e(String k, String v) {
    return new SortedRun.Entry(b(k), b(v));
  }

  @Test
  void buildsThenPointLooksUp(@TempDir Path dir) throws IOException {
    List<SortedRun.Entry> es = List.of(e("addr1", "v1"), e("addr2", "v2"), e("addr3", "v3"));
    try (SortedRun r = SortedRun.build(dir, "r", es.iterator(), es.size(), 10)) {
      assertArrayEquals(b("v2"), r.get(b("addr2")).orElseThrow());
      assertArrayEquals(b("v1"), r.get(b("addr1")).orElseThrow());
      assertArrayEquals(b("v3"), r.get(b("addr3")).orElseThrow());
      assertTrue(r.get(b("addrX")).isEmpty(), "absent key");
      assertTrue(r.get(b("a")).isEmpty(), "a prefix of a key is not a key");
      assertEquals(3, r.size());
    }
  }

  @Test
  void getAllReturnsEveryValueOfADuplicateKey(@TempDir Path dir) throws IOException {
    // A multimap entry: the key "addr" repeats with three distinct values (sorted by key, then
    // value).
    List<SortedRun.Entry> es =
        List.of(e("addr", "r1"), e("addr", "r2"), e("addr", "r3"), e("zzz", "r9"));
    try (SortedRun r = SortedRun.build(dir, "r", es.iterator(), es.size(), 10)) {
      Set<String> vals =
          r.getAll(b("addr")).stream().map(x -> new String(x, UTF_8)).collect(Collectors.toSet());
      assertEquals(Set.of("r1", "r2", "r3"), vals);
      assertEquals(List.of(), r.getAll(b("nope")), "absent multimap key");
      assertArrayEquals(b("r9"), r.get(b("zzz")).orElseThrow());
    }
  }

  @Test
  void scanReturnsEntriesUnderAPrefixOnly(@TempDir Path dir) throws IOException {
    List<SortedRun.Entry> es = List.of(e("aa", "1"), e("ab", "2"), e("az", "3"), e("ba", "9"));
    try (SortedRun r = SortedRun.build(dir, "r", es.iterator(), es.size(), 10)) {
      List<String> keys = new ArrayList<>();
      r.scan(b("a")).forEachRemaining(en -> keys.add(new String(en.key(), UTF_8)));
      assertEquals(List.of("aa", "ab", "az"), keys, "prefix 'a' matches aa/ab/az but not ba");
    }
  }

  @Test
  void allIteratesInSortedKeyValueOrder(@TempDir Path dir) throws IOException {
    List<SortedRun.Entry> es = List.of(e("k1", "a"), e("k1", "b"), e("k2", "c"));
    try (SortedRun r = SortedRun.build(dir, "r", es.iterator(), es.size(), 10)) {
      List<String> seen = new ArrayList<>();
      r.all()
          .forEachRemaining(
              en -> seen.add(new String(en.key(), UTF_8) + "=" + new String(en.value(), UTF_8)));
      assertEquals(List.of("k1=a", "k1=b", "k2=c"), seen);
    }
  }

  @Test
  void survivesReopen(@TempDir Path dir) throws IOException {
    List<SortedRun.Entry> es = List.of(e("k1", "v1"), e("k2", "v2"));
    SortedRun.build(dir, "r", es.iterator(), es.size(), 10).close();
    try (SortedRun r = SortedRun.open(dir, "r")) {
      assertArrayEquals(b("v2"), r.get(b("k2")).orElseThrow());
      assertEquals(2, r.size());
    }
  }

  @Test
  void manyVariableLengthKeysPointLookup(@TempDir Path dir) throws IOException {
    int n = 5000;
    List<SortedRun.Entry> es = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      es.add(new SortedRun.Entry(key(i), b("v" + i))); // variable-length string-ish keys
    }
    es.sort((x, y) -> Arrays.compareUnsigned(x.key(), y.key()));
    try (SortedRun r = SortedRun.build(dir, "r", es.iterator(), n, 10)) {
      assertEquals(n, r.size());
      for (int i = 0; i < n; i += 37) {
        assertArrayEquals(b("v" + i), r.get(key(i)).orElseThrow(), "i=" + i);
      }
      assertTrue(r.get(key(n + 1)).isEmpty(), "absent across the whole run");
    }
  }

  // ---- negative: the build streams sorted input; a caller bug (out-of-order) must fail loudly.

  @Test
  void buildRejectsOutOfOrderInput(@TempDir Path dir) {
    List<SortedRun.Entry> es = List.of(e("b", "1"), e("a", "2")); // descending — illegal
    StorageException ex =
        assertThrows(
            StorageException.class, () -> SortedRun.build(dir, "r", es.iterator(), es.size(), 10));
    assertTrue(ex.getMessage().toLowerCase().contains("sort"), ex.getMessage());
  }

  @Test
  void openRejectsACorruptHeader(@TempDir Path dir) throws IOException {
    List<SortedRun.Entry> es = List.of(e("k", "v"));
    SortedRun.build(dir, "r", es.iterator(), es.size(), 10).close();
    byte[] idx = Files.readAllBytes(dir.resolve("r.sidx"));
    idx[0] ^= 0xFF; // corrupt the magic
    Files.write(dir.resolve("r.sidx"), idx);
    assertThrows(StorageException.class, () -> SortedRun.open(dir, "r"));
  }

  private static byte[] key(int i) {
    return ("key-" + i).getBytes(UTF_8);
  }
}
