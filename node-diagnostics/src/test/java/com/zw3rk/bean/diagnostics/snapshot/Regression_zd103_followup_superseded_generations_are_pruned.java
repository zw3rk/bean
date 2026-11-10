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
package com.zw3rk.bean.diagnostics.snapshot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD103 follow-up (owner 2026-11-10): a rebuild publishes a new multi-GB generation and used to
 * leave the old one behind. The node now keeps the selected generation and the previous one
 * (default {@code -Dcardano.bean.snapshot.generations.keep=2}) and deletes older ones; the selected
 * generation is never deleted and a value below 1 is the opt-out.
 */
final class Regression_zd103_followup_superseded_generations_are_pruned {

  private static SnapshotUtxoStores.RawBaseFactory emptyFactory() {
    return new SnapshotUtxoStores.RawBaseFactory() {
      @Override
      public RawUtxoStore fromTables(Path tablesFile, int networkId, Path utxoDir)
          throws IOException {
        return RawUtxoStore.build(utxoDir, List.<RawUtxoStore.Entry>of().iterator());
      }

      @Override
      public RawUtxoStore fromGenesis(Path shelleyGenesisFile, Path utxoDir) {
        throw new AssertionError("tables-backed test must not use genesis");
      }
    };
  }

  private static Set<String> generations(Path baseCache) throws IOException {
    Path dir = baseCache.resolve(SnapshotGeneration.GENERATIONS);
    if (!Files.isDirectory(dir)) {
      dir = baseCache;
    }
    try (var children = Files.list(dir)) {
      Set<String> out = new TreeSet<>();
      children.forEach(c -> out.add(c.getFileName().toString()));
      return out;
    }
  }

  private static String selected(Path baseCache) throws IOException {
    return Files.readString(baseCache.resolve(SnapshotGeneration.CURRENT)).trim();
  }

  /** (-) Three successive rebuilds leave the selected generation and exactly one previous. */
  @Test
  void threeRebuildsKeepCurrentPlusOne(@TempDir Path root) throws Exception {
    Path tables = root.resolve("tables");
    Path baseCache = root.resolve("base-cache");
    LedgerPoint base = new LedgerPoint(1, new byte[32]);
    var factory = emptyFactory();
    String first = null;
    String second = null;
    for (int i = 1; i <= 3; i++) {
      Files.write(tables, new byte[] {(byte) i}); // a new source digest, so a new generation
      try (SnapshotUtxoStores.Stores ignored =
          SnapshotUtxoStores.build(
              root.resolve("run-" + i), baseCache, tables, 0, null, base, base, factory)) {}
      if (i == 1) {
        first = selected(baseCache);
      } else if (i == 2) {
        second = selected(baseCache);
        Path manifest =
            baseCache
                .resolve(SnapshotGeneration.GENERATIONS)
                .resolve(first)
                .resolve(SnapshotGeneration.MANIFEST);
        Files.setLastModifiedTime(manifest, FileTime.fromMillis(1_000)); // clearly the oldest
      }
    }
    Set<String> left = generations(baseCache);
    assertEquals(2, left.size(), left.toString());
    assertTrue(left.contains(selected(baseCache)), "the selected generation is never deleted");
    assertTrue(left.contains(second), "the previous generation is kept");
    assertFalse(left.contains(first), "the older one is deleted");
  }

  private static Path fakeGeneration(Path generations, char id, long mtime) throws IOException {
    Path dir = Files.createDirectories(generations.resolve(String.valueOf(id).repeat(64)));
    Path manifest = Files.write(dir.resolve(SnapshotGeneration.MANIFEST), new byte[] {1});
    Files.write(dir.resolve("utxo.dat"), new byte[100]);
    Files.setLastModifiedTime(manifest, FileTime.fromMillis(mtime));
    return dir;
  }

  /** (+/-) keep=1 deletes everything but the selected; keep=3 deletes only the oldest. */
  @Test
  void keepCountsTheSelectedGenerationAndNeverDeletesIt(@TempDir Path root) throws Exception {
    Path gens = Files.createDirectories(root.resolve("generations"));
    fakeGeneration(gens, 'a', 1_000);
    fakeGeneration(gens, 'b', 2_000);
    fakeGeneration(gens, 'c', 3_000);
    Path selected = fakeGeneration(gens, 'd', 0); // the oldest by time, but selected

    SnapshotGeneration.pruneSuperseded(gens, selected.getFileName().toString(), 3);
    try (var left = Files.list(gens)) {
      assertEquals(
          Set.of("b".repeat(64), "c".repeat(64), "d".repeat(64)),
          Set.copyOf(left.map(p -> p.getFileName().toString()).toList()),
          "keep=3: the selected + the two newest others");
    }
    SnapshotGeneration.pruneSuperseded(gens, selected.getFileName().toString(), 1);
    try (var left = Files.list(gens)) {
      assertEquals(
          List.of("d".repeat(64)), left.map(p -> p.getFileName().toString()).toList());
    }
  }

  /** (+) The opt-out: a keep below 1 deletes nothing. */
  @Test
  void aKeepBelowOneIsTheOptOut(@TempDir Path root) throws Exception {
    Path gens = Files.createDirectories(root.resolve("generations"));
    fakeGeneration(gens, 'a', 1_000);
    Path selected = fakeGeneration(gens, 'b', 2_000);
    SnapshotGeneration.pruneSuperseded(gens, selected.getFileName().toString(), 0);
    assertEquals(2, generations(root).size());
  }
}
