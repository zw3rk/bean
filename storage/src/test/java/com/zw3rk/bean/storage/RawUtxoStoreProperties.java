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
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

/**
 * Differential properties for {@link RawUtxoStore}: a freshly built store must behave exactly like
 * the {@link LinkedHashMap} reference it was built from, across the whole input space — every
 * present key returns its verbatim value, every absent key returns empty, and {@code size} agrees.
 * This is the oracle that pins the sorted-index lookup against a trivially-correct map; a single
 * example might miss the ordering/collision corners (shared txId prefixes, many indices per txId,
 * zero-length and zero-byte values) that a generated corpus hits directly.
 */
class RawUtxoStoreProperties {

  /**
   * A generated UTxO: a small txId seed (so shared prefixes and collisions occur), ix and value.
   */
  private record Kv(int seed, long ix, byte[] value) {}

  @Provide
  Arbitrary<List<Kv>> utxoSets() {
    Arbitrary<Integer> seed = Arbitraries.integers().between(0, 60);
    Arbitrary<Long> ix = Arbitraries.longs().between(0, 8);
    Arbitrary<byte[]> value =
        Arbitraries.bytes().array(byte[].class).ofMinSize(0).ofMaxSize(48); // incl. empty values
    Arbitrary<Kv> kv = Combinators.combine(seed, ix, value).as(Kv::new);
    return kv.list().ofMaxSize(150);
  }

  @Property(tries = 200)
  void matchesReferenceMap(@ForAll("utxoSets") List<Kv> generated) throws IOException {
    // De-duplicate to the UTxO invariant: each (txId, ix) key is unique (last write wins).
    LinkedHashMap<Long, Kv> reference = new LinkedHashMap<>();
    for (Kv kv : generated) {
      reference.put(((long) kv.seed << 8) | kv.ix, kv);
    }

    Path dir = Files.createTempDirectory("rawutxo-prop");
    try {
      List<RawUtxoStore.Entry> entries =
          reference.values().stream()
              .map(kv -> new RawUtxoStore.Entry(txId(kv.seed), kv.ix, kv.value))
              .toList();
      try (RawUtxoStore store = RawUtxoStore.build(dir, entries.iterator())) {
        assertEquals(reference.size(), store.size());

        // Every key in the reference resolves to its exact bytes, and is reported present.
        for (Kv kv : reference.values()) {
          assertArrayEquals(
              kv.value,
              store.get(txId(kv.seed), kv.ix).orElseThrow(),
              "value mismatch for seed=" + kv.seed + " ix=" + kv.ix);
          assertTrue(store.contains(txId(kv.seed), kv.ix));
        }

        // Keys never inserted are absent: an out-of-range seed, and unused indices of used seeds.
        assertTrue(store.get(txId(999), 0).isEmpty());
        for (int seed = 0; seed <= 60; seed++) {
          for (long ix = 0; ix < 8; ix++) {
            if (!reference.containsKey(((long) seed << 8) | ix)) {
              assertTrue(store.get(txId(seed), ix).isEmpty(), "phantom seed=" + seed + " ix=" + ix);
            }
          }
        }
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  /** A deterministic 32-byte txId from a seed — injective over the generated seed range. */
  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[1] = (byte) seed;
    id[31] = (byte) (seed * 7); // perturb the tail so comparison spans the whole key
    return id;
  }

  private static void deleteRecursively(Path dir) throws IOException {
    try (var paths = Files.walk(dir)) {
      paths
          .sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (IOException e) {
                  throw new UncheckedIOException(e);
                }
              });
    }
  }
}
