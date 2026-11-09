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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD103: a deleted or unreadable generation named by {@code CURRENT} used to abort the boot with an
 * {@link IOException}. The raw base is a cache derived from the source file, so a damaged selected
 * generation is stale like a source mismatch and is rebuilt instead.
 */
final class Regression_zd103_damaged_raw_base_generation_is_rebuilt {

  private static SnapshotUtxoStores.RawBaseFactory countingEmptyFactory(AtomicInteger builds) {
    return new SnapshotUtxoStores.RawBaseFactory() {
      @Override
      public RawUtxoStore fromTables(Path tablesFile, int networkId, Path utxoDir)
          throws IOException {
        builds.incrementAndGet();
        return RawUtxoStore.build(utxoDir, List.<RawUtxoStore.Entry>of().iterator());
      }

      @Override
      public RawUtxoStore fromGenesis(Path shelleyGenesisFile, Path utxoDir) {
        throw new AssertionError("tables-backed test must not use genesis");
      }
    };
  }

  private static void deleteTree(Path tree) throws IOException {
    try (var walk = Files.walk(tree)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(p);
      }
    }
  }

  private static String selectedGeneration(Path baseCache) throws IOException {
    return Files.readString(baseCache.resolve(SnapshotGeneration.CURRENT)).trim();
  }

  /** (-) The selected generation directory is gone: the next boot rebuilds and succeeds. */
  @Test
  void aDeletedSelectedGenerationIsRebuilt(@TempDir Path root) throws Exception {
    Path tables = Files.write(root.resolve("tables"), new byte[] {1});
    Path baseCache = root.resolve("base-cache");
    LedgerPoint base = new LedgerPoint(1, new byte[32]);
    AtomicInteger builds = new AtomicInteger();
    SnapshotUtxoStores.RawBaseFactory factory = countingEmptyFactory(builds);

    try (SnapshotUtxoStores.Stores ignored =
        SnapshotUtxoStores.build(
            root.resolve("run-one"), baseCache, tables, 0, null, base, base, factory)) {}
    deleteTree(
        baseCache.resolve(SnapshotGeneration.GENERATIONS).resolve(selectedGeneration(baseCache)));

    try (SnapshotUtxoStores.Stores ignored =
        SnapshotUtxoStores.build(
            root.resolve("run-two"), baseCache, tables, 0, null, base, base, factory)) {}

    assertEquals(2, builds.get(), "the damaged generation is rebuilt, not fatal");
  }

  /** (-) A corrupt manifest in the selected generation is rebuilt too. */
  @Test
  void aCorruptSelectedManifestIsRebuilt(@TempDir Path root) throws Exception {
    Path tables = Files.write(root.resolve("tables"), new byte[] {1});
    Path baseCache = root.resolve("base-cache");
    LedgerPoint base = new LedgerPoint(1, new byte[32]);
    AtomicInteger builds = new AtomicInteger();
    SnapshotUtxoStores.RawBaseFactory factory = countingEmptyFactory(builds);

    try (SnapshotUtxoStores.Stores ignored =
        SnapshotUtxoStores.build(
            root.resolve("run-one"), baseCache, tables, 0, null, base, base, factory)) {}
    Path manifest =
        baseCache
            .resolve(SnapshotGeneration.GENERATIONS)
            .resolve(selectedGeneration(baseCache))
            .resolve(SnapshotGeneration.MANIFEST);
    Files.write(manifest, new byte[] {0, 1, 2});

    try (SnapshotUtxoStores.Stores ignored =
        SnapshotUtxoStores.build(
            root.resolve("run-two"), baseCache, tables, 0, null, base, base, factory)) {}

    assertEquals(2, builds.get());
    assertTrue(Files.exists(baseCache.resolve(SnapshotGeneration.CURRENT)));
  }

  /** (+) An intact selected generation is still reused without a rebuild. */
  @Test
  void anIntactGenerationIsStillReused(@TempDir Path root) throws Exception {
    Path tables = Files.write(root.resolve("tables"), new byte[] {1});
    Path baseCache = root.resolve("base-cache");
    LedgerPoint base = new LedgerPoint(1, new byte[32]);
    AtomicInteger builds = new AtomicInteger();
    SnapshotUtxoStores.RawBaseFactory factory = countingEmptyFactory(builds);

    try (SnapshotUtxoStores.Stores ignored =
        SnapshotUtxoStores.build(
            root.resolve("run-one"), baseCache, tables, 0, null, base, base, factory)) {}
    try (SnapshotUtxoStores.Stores ignored =
        SnapshotUtxoStores.build(
            root.resolve("run-two"), baseCache, tables, 0, null, base, base, factory)) {}

    assertEquals(1, builds.get());
  }
}
