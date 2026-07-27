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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

/** {@link IndexSegment} differential vs a {@link TreeMap} oracle over random entries (rule 4/8). */
class IndexSegmentProperties {

  @Property(tries = 200)
  void getAndScanMatchTreeMap(@ForAll("entryMaps") Map<String, String> oracle) throws IOException {
    Path dir = Files.createTempDirectory("idxseg-prop");
    try {
      List<IndexSegment.Entry> entries =
          oracle.entrySet().stream()
              .map(e -> new IndexSegment.Entry(bytes(e.getKey()), bytes(e.getValue())))
              .toList();
      try (IndexSegment seg = IndexSegment.build(dir, entries.iterator())) {
        assertEquals(oracle.size(), seg.size());

        // Every key resolves to its value; an absent key is empty.
        for (Map.Entry<String, String> e : oracle.entrySet()) {
          assertArrayEquals(bytes(e.getValue()), seg.get(bytes(e.getKey())).orElseThrow(), e.getKey());
          assertTrue(seg.containsKey(bytes(e.getKey())));
        }
        assertTrue(seg.get(bytes("\0absent\0")).isEmpty());

        // A full scan (empty prefix) yields every entry in sorted key order.
        List<String> scanned =
            seg.scanPrefix(new byte[0]).stream()
                .map(en -> new String(en.key(), StandardCharsets.UTF_8))
                .toList();
        List<String> sortedKeys =
            oracle.keySet().stream().sorted(Comparator.naturalOrder()).toList();
        assertEquals(sortedKeys, scanned);
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  @Provide
  Arbitrary<Map<String, String>> entryMaps() {
    Arbitrary<String> keys =
        Arbitraries.strings().withCharRange('a', 'z').ofMinLength(1).ofMaxLength(10);
    Arbitrary<String> values = Arbitraries.strings().withCharRange('a', 'z').ofMaxLength(16);
    return Arbitraries.maps(keys, values).ofMaxSize(60); // a Map -> keys are unique
  }

  private static byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  private static void deleteRecursively(Path dir) throws IOException {
    try (Stream<Path> walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (IOException ignored) {
                  // best-effort temp cleanup
                }
              });
    }
  }
}
