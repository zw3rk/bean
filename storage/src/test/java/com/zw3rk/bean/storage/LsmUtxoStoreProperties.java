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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

/**
 * The engine oracle: after any interleaving of puts, deletes and flushes, {@link LsmUtxoStore} must
 * agree exactly with a trivially-correct {@link HashMap} of the live UTxO. This pins the
 * memtable-over-runs merge (newest-wins, tombstones shadowing older runs, flush moving the settled
 * prefix to disk) against a reference, across the corners a single example would miss (a key
 * created, flushed, then deleted in a later run; re-flushes; many keys per txId).
 */
class LsmUtxoStoreProperties {

  /** kind: 0–5 put, 6–7 delete, 8–9 flush. */
  private record Op(int kind, int seed, long ix, byte[] value) {}

  @Provide
  Arbitrary<List<Op>> opSequences() {
    Arbitrary<Integer> kind = Arbitraries.integers().between(0, 9);
    Arbitrary<Integer> seed = Arbitraries.integers().between(0, 40);
    Arbitrary<Long> ix = Arbitraries.longs().between(0, 4);
    Arbitrary<byte[]> value = Arbitraries.bytes().array(byte[].class).ofMinSize(0).ofMaxSize(16);
    Arbitrary<Op> op = Combinators.combine(kind, seed, ix, value).as(Op::new);
    return op.list().ofMaxSize(400);
  }

  @Property(tries = 120)
  void mergesLikeReference(@ForAll("opSequences") List<Op> ops) throws IOException {
    Path dir = Files.createTempDirectory("lsm-prop");
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY, 3)) {
      // Model the UTxO insert-once/delete-once invariant the store assumes: a key is created at
      // most
      // once (never re-put), and only a currently-live key can be spent.
      Map<Long, byte[]> ref = new HashMap<>(); // currently live
      Set<Long> created = new HashSet<>(); // ever created
      long slot = 0;
      for (Op op : ops) {
        slot++;
        long key = ((long) op.seed << 8) | op.ix;
        switch (op.kind) {
          case 6, 7 -> {
            if (ref.containsKey(key)) {
              store.delete(txId(op.seed), op.ix, slot);
              ref.remove(key);
            }
          }
          case 8, 9 -> {
            store.flush(slot); // flush everything settled so far
            store.compactOnce(); // interleave compaction so the merge meets the oracle
          }
          default -> {
            if (!created.contains(key)) {
              store.put(txId(op.seed), op.ix, op.value, slot);
              created.add(key);
              ref.put(key, op.value);
            }
          }
        }
      }
      store.flush(slot); // drain the remainder to runs
      store.compactFully(); // fully compact, then check the merged result still matches the oracle

      for (int seed = 0; seed <= 40; seed++) {
        for (long ix = 0; ix < 4; ix++) {
          long key = ((long) seed << 8) | ix;
          Optional<byte[]> got = store.get(txId(seed), ix);
          if (ref.containsKey(key)) {
            assertArrayEquals(ref.get(key), got.orElseThrow(), "seed=" + seed + " ix=" + ix);
          } else {
            assertTrue(got.isEmpty(), "phantom seed=" + seed + " ix=" + ix);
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
