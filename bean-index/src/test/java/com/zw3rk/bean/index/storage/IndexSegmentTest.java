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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Off-heap sorted variable-key store: lookup, prefix scan, reopen, TreeMap differential. */
final class IndexSegmentTest {

  @TempDir Path dir;

  private static byte[] b(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  private static IndexSegment.Entry e(String k, String v) {
    return new IndexSegment.Entry(b(k), b(v));
  }

  @Test
  void getAndContains() throws IOException {
    try (IndexSegment seg =
        IndexSegment.build(dir.resolve("a"), List.of(e("bob", "1"), e("alice", "2"), e("carol", "3")).iterator())) {
      assertEquals(3, seg.size());
      assertArrayEquals(b("2"), seg.get(b("alice")).orElseThrow());
      assertTrue(seg.containsKey(b("bob")));
      assertTrue(seg.get(b("zzz")).isEmpty());
      assertFalse(seg.containsKey(b("zzz")));
    }
  }

  @Test
  void scanPrefixReturnsSortedMatches() throws IOException {
    try (IndexSegment seg =
        IndexSegment.build(
            dir.resolve("b"),
            List.of(e("addr_b", "2"), e("addr_a", "1"), e("xyz", "9"), e("addr_c", "3")).iterator())) {
      List<String> keys = seg.scanPrefix(b("addr_")).stream().map(x -> new String(x.key(), StandardCharsets.UTF_8)).toList();
      assertEquals(List.of("addr_a", "addr_b", "addr_c"), keys);
      assertTrue(seg.scanPrefix(b("zzz_none")).isEmpty());
    }
  }

  @Test
  void emptySegment() throws IOException {
    try (IndexSegment seg = IndexSegment.build(dir.resolve("c"), Collections.emptyIterator())) {
      assertEquals(0, seg.size());
      assertTrue(seg.get(b("x")).isEmpty());
      assertTrue(seg.scanPrefix(b("x")).isEmpty());
    }
  }

  @Test
  void reopenReadsBack() throws IOException {
    IndexSegment.build(dir.resolve("d"), List.of(e("k", "v")).iterator()).close();
    try (IndexSegment seg = IndexSegment.open(dir.resolve("d"))) {
      assertArrayEquals(b("v"), seg.get(b("k")).orElseThrow());
    }
  }

  @Test
  void differentialAgainstTreeMap() throws IOException {
    TreeMap<String, String> oracle = new TreeMap<>();
    List<IndexSegment.Entry> entries = new ArrayList<>();
    for (int i = 0; i < 200; i++) {
      String k = String.format("k%03d", (i * 7) % 200); // a permutation of k000..k199 (unique keys)
      String v = "val" + i;
      oracle.put(k, v);
      entries.add(e(k, v));
    }
    try (IndexSegment seg = IndexSegment.build(dir.resolve("diff"), entries.iterator())) {
      assertEquals(oracle.size(), seg.size());
      for (var entry : oracle.entrySet()) {
        assertArrayEquals(b(entry.getValue()), seg.get(b(entry.getKey())).orElseThrow(), entry.getKey());
      }
      assertTrue(seg.get(b("k200")).isEmpty());
      assertTrue(seg.get(b("nope")).isEmpty());
      // prefix "k0" -> k000..k099 in sorted order.
      List<String> prefixed =
          seg.scanPrefix(b("k0")).stream().map(x -> new String(x.key(), StandardCharsets.UTF_8)).toList();
      assertEquals(new ArrayList<>(oracle.subMap("k0", "k1").keySet()), prefixed);
    }
  }
}
