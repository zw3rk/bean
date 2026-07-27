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
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.index.storage.SortedRun.Entry;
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
 * The k-way merge + per-key {@link MergePolicy} reduction ({@link SortedMerge}) — LSM compaction.
 */
final class SortedMergeTest {

  private static byte[] b(String s) {
    return s.getBytes(UTF_8);
  }

  private static Entry e(String k, String v) {
    return new Entry(b(k), b(v));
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

  private static SortedRun run(Path dir, String name, List<Entry> sorted) throws IOException {
    return SortedRun.build(dir, name, sorted.iterator(), sorted.size(), 10);
  }

  private static List<String> drain(java.util.Iterator<Entry> it) {
    List<String> out = new ArrayList<>();
    it.forEachRemaining(
        en -> out.add(new String(en.key(), UTF_8) + "=" + new String(en.value(), UTF_8)));
    return out;
  }

  private static Set<String> set(List<byte[]> vs) {
    return vs.stream().map(v -> new String(v, UTF_8)).collect(Collectors.toSet());
  }

  @Test
  void mergesRunsIntoOneSortedStream(@TempDir Path dir) throws IOException {
    try (SortedRun r1 = run(dir, "a", List.of(e("a", "1"), e("c", "3")));
        SortedRun r2 = run(dir, "b", List.of(e("b", "2"), e("d", "4")))) {
      var merged = SortedMerge.merge(List.of(r1.all(), r2.all()), new MergePolicy.KeepAll());
      assertEquals(List.of("a=1", "b=2", "c=3", "d=4"), drain(merged));
    }
  }

  @Test
  void keepAllDedupsExactDuplicatesAcrossRuns(@TempDir Path dir) throws IOException {
    try (SortedRun r1 = run(dir, "a", List.of(e("k", "v"), e("k", "w")));
        SortedRun r2 = run(dir, "b", List.of(e("k", "v")))) { // (k,v) appears in both
      var merged = SortedMerge.merge(List.of(r1.all(), r2.all()), new MergePolicy.KeepAll());
      assertEquals(List.of("k=v", "k=w"), drain(merged), "the (k,v) duplicate is collapsed");
    }
  }

  @Test
  void keepFirstCollapsesAKeyToOneValue(@TempDir Path dir) throws IOException {
    // A unique-key collision carries equal values (e.g. a datum hash → the same datum).
    try (SortedRun r1 = run(dir, "a", List.of(e("hash", "datum")));
        SortedRun r2 = run(dir, "b", List.of(e("hash", "datum")))) {
      var merged = SortedMerge.merge(List.of(r1.all(), r2.all()), new MergePolicy.KeepFirst());
      assertEquals(List.of("hash=datum"), drain(merged));
    }
  }

  @Test
  void accumulateSumsAllValuesOfAKey(@TempDir Path dir) throws IOException {
    try (SortedRun r1 = run(dir, "a", List.of(new Entry(b("s"), enc(5))));
        SortedRun r2 = run(dir, "b", List.of(new Entry(b("s"), enc(3))))) {
      var merged = SortedMerge.merge(List.of(r1.all(), r2.all()), new MergePolicy.Accumulate(SUM));
      List<Long> out = new ArrayList<>();
      merged.forEachRemaining(en -> out.add(dec(en.value())));
      assertEquals(List.of(8L), out, "assetSupply-style sum: 5 + 3");
    }
  }

  @Test
  void accumulateMinKeepsTheSmallest(@TempDir Path dir) throws IOException {
    try (SortedRun r1 = run(dir, "a", List.of(new Entry(b("first"), enc(100))));
        SortedRun r2 = run(dir, "b", List.of(new Entry(b("first"), enc(40))))) {
      var merged = SortedMerge.merge(List.of(r1.all(), r2.all()), new MergePolicy.Accumulate(MIN));
      List<Long> out = new ArrayList<>();
      merged.forEachRemaining(en -> out.add(dec(en.value())));
      assertEquals(List.of(40L), out, "assetFirstMint-style min");
    }
  }

  @Test
  void mergedStreamRebuildsIntoACompactedRun(@TempDir Path dir) throws IOException {
    // Compaction proper: merge two runs + the memtable, then build the result into one run.
    SortedMemtable mt = new SortedMemtable();
    mt.add(b("addr"), b("ref3"));
    try (SortedRun r1 = run(dir, "a", List.of(e("addr", "ref1")));
        SortedRun r2 = run(dir, "b", List.of(e("addr", "ref2"), e("zzz", "z")))) {
      var merged =
          SortedMerge.merge(
              List.of(r1.all(), r2.all(), mt.sortedEntries()), new MergePolicy.KeepAll());
      try (SortedRun c = SortedRun.build(dir, "compact", merged, 100, 10)) {
        assertEquals(Set.of("ref1", "ref2", "ref3"), set(c.getAll(b("addr"))), "nothing lost");
        assertArrayEquals(b("z"), c.get(b("zzz")).orElseThrow());
        assertEquals(4, c.size());
      }
    }
  }

  @Test
  void emptyInputsYieldNothing() {
    var merged = SortedMerge.merge(List.of(), new MergePolicy.KeepAll());
    assertFalse(merged.hasNext());
  }
}
