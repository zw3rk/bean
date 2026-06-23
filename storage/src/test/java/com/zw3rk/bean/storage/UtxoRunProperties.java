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
 * Differential properties for {@link UtxoRun}: a freshly built run must behave exactly like the
 * reference {@link LinkedHashMap} it was built from — every present key returns its verbatim value,
 * every tombstoned key returns {@code Tombstone}, every never-built key returns {@code Absent}, and
 * the bloom filter <b>never drops a built key</b> (no false negatives, present or tombstone). The
 * generated corpus hits the corners (shared txId prefixes, many indices per txId, empty values,
 * interleaved tombstones) a single example would miss.
 */
class UtxoRunProperties {

  private record Kv(int seed, long ix, byte[] value, boolean tombstone) {}

  @Provide
  Arbitrary<List<Kv>> utxoSets() {
    Arbitrary<Integer> seed = Arbitraries.integers().between(0, 60);
    Arbitrary<Long> ix = Arbitraries.longs().between(0, 8);
    Arbitrary<byte[]> value = Arbitraries.bytes().array(byte[].class).ofMinSize(0).ofMaxSize(48);
    Arbitrary<Boolean> tomb = Arbitraries.of(true, false, false, false); // ~25% tombstones
    Arbitrary<Kv> kv = Combinators.combine(seed, ix, value, tomb).as(Kv::new);
    return kv.list().ofMaxSize(150);
  }

  @Property(tries = 200)
  void matchesReferenceMap(@ForAll("utxoSets") List<Kv> generated) throws IOException {
    // De-duplicate to the UTxO invariant: each (txId, ix) key is unique (last write wins).
    LinkedHashMap<Long, Kv> reference = new LinkedHashMap<>();
    for (Kv kv : generated) {
      reference.put(((long) kv.seed << 8) | kv.ix, kv);
    }

    Path dir = Files.createTempDirectory("utxorun-prop");
    try {
      List<UtxoRun.Entry> entries =
          reference.values().stream()
              .map(
                  kv ->
                      kv.tombstone
                          ? UtxoRun.Entry.tombstone(txId(kv.seed), kv.ix)
                          : UtxoRun.Entry.of(txId(kv.seed), kv.ix, kv.value))
              .toList();
      try (UtxoRun run =
          UtxoRun.build(dir, "run", entries.iterator(), BloomFilter.DEFAULT_BITS_PER_KEY)) {
        assertEquals(reference.size(), run.size());

        for (Kv kv : reference.values()) {
          UtxoLookup l = run.get(txId(kv.seed), kv.ix);
          assertFalse(
              l instanceof UtxoLookup.Absent,
              "bloom/index dropped a built key seed=" + kv.seed + " ix=" + kv.ix);
          if (kv.tombstone) {
            assertInstanceOf(UtxoLookup.Tombstone.class, l);
          } else {
            assertArrayEquals(kv.value, ((UtxoLookup.Present) l).value());
          }
        }

        // Keys never inserted are absent (a bloom false positive still resolves to Absent).
        assertInstanceOf(UtxoLookup.Absent.class, run.get(txId(999), 0));
        for (int seed = 0; seed <= 60; seed++) {
          for (long ix = 0; ix < 8; ix++) {
            if (!reference.containsKey(((long) seed << 8) | ix)) {
              assertInstanceOf(
                  UtxoLookup.Absent.class,
                  run.get(txId(seed), ix),
                  "phantom seed=" + seed + " ix=" + ix);
            }
          }
        }
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[1] = (byte) seed;
    id[31] = (byte) (seed * 7);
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
