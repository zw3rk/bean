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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BinaryOperator;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The in-RAM sorted write buffer ({@link SortedMemtable}) and its flush to a {@link SortedRun}. */
final class SortedMemtableTest {

  private static byte[] b(String s) {
    return s.getBytes(UTF_8);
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

  private static Set<String> set(List<byte[]> vs) {
    return vs.stream().map(v -> new String(v, UTF_8)).collect(Collectors.toSet());
  }

  @Test
  void putAddMergeThenFlushToRunRoundTrips(@TempDir Path dir) throws IOException {
    SortedMemtable mt = new SortedMemtable();
    mt.put(b("m1"), b("match1")); // unique KV
    mt.add(b("addr"), b("ref1")); // multimap
    mt.add(b("addr"), b("ref2"));
    mt.merge(b("asset"), enc(5), SUM); // accumulator: 5
    mt.merge(b("asset"), enc(3), SUM); // → 8
    mt.merge(b("first"), enc(100), MIN); // accumulator: 100
    mt.merge(b("first"), enc(40), MIN); // → 40
    assertEquals(5, mt.pairCount(), "m1, addr×2, asset, first");

    try (SortedRun r = SortedRun.build(dir, "r", mt.sortedEntries(), mt.pairCount(), 10)) {
      assertArrayEquals(b("match1"), r.get(b("m1")).orElseThrow());
      assertEquals(Set.of("ref1", "ref2"), set(r.getAll(b("addr"))));
      assertEquals(8, dec(r.get(b("asset")).orElseThrow()), "sum merge");
      assertEquals(40, dec(r.get(b("first")).orElseThrow()), "min merge");
      assertEquals(5, r.size());
    }
  }

  @Test
  void putReplacesWithinTheBuffer() {
    SortedMemtable mt = new SortedMemtable();
    mt.put(b("k"), b("v1"));
    mt.put(b("k"), b("v2"));
    assertArrayEquals(b("v2"), mt.get(b("k")).orElseThrow());
    assertEquals(1, mt.pairCount(), "replace does not grow the pair count");
  }

  @Test
  void addAccumulatesEveryValue() {
    SortedMemtable mt = new SortedMemtable();
    mt.add(b("k"), b("a"));
    mt.add(b("k"), b("b"));
    assertEquals(Set.of("a", "b"), set(mt.getAll(b("k"))));
    assertEquals(2, mt.pairCount());
  }

  @Test
  void sortedEntriesAreInUnsignedKeyOrder() {
    SortedMemtable mt = new SortedMemtable();
    mt.put(b("c"), b("3"));
    mt.put(b("a"), b("1"));
    mt.put(b("b"), b("2"));
    List<String> keys = new ArrayList<>();
    mt.sortedEntries().forEachRemaining(e -> keys.add(new String(e.key(), UTF_8)));
    assertEquals(List.of("a", "b", "c"), keys);
  }

  @Test
  void byteSizeTracksContentAndClearResets() {
    SortedMemtable mt = new SortedMemtable();
    assertTrue(mt.isEmpty());
    mt.add(b("kk"), b("vvv")); // 2 + 3 bytes
    assertEquals(5, mt.byteSize());
    mt.add(b("kk"), b("w")); // + 2 + 1
    assertEquals(8, mt.byteSize());
    mt.clear();
    assertTrue(mt.isEmpty());
    assertEquals(0, mt.byteSize());
    assertEquals(0, mt.pairCount());
  }

  @Test
  void mergeFoldsRepeatedlyWithoutReadingBack() {
    SortedMemtable mt = new SortedMemtable();
    mt.merge(b("s"), enc(1), SUM);
    mt.merge(b("s"), enc(2), SUM);
    mt.merge(b("s"), enc(3), SUM);
    assertEquals(6, dec(mt.get(b("s")).orElseThrow()), "1+2+3 accumulated in-buffer");
    assertEquals(1, mt.pairCount(), "one accumulated key");
  }
}
