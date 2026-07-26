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
package com.zw3rk.bean.diagnostics.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SnapshotUtxoStoresTest {

  @Test
  void pureRelayBuildsNoBaseOrOverlay(@TempDir Path dbDir) throws Exception {
    SnapshotUtxoStores.Stores stores =
        SnapshotUtxoStores.build(
            dbDir,
            null,
            0,
            null,
            null,
            new LedgerPoint(0, new byte[32]),
            new RejectingBaseFactory());

    assertNull(stores.rawUtxo());
    assertNull(stores.snapshotUtxo());
    assertFalse(stores.overlayResumed());
  }

  @Test
  void closingTheAggregateReleasesRawMappingsAndOverlayLocks(@TempDir Path dbDir) throws Exception {
    Path tables = Files.write(dbDir.resolve("tables"), new byte[] {1});
    LedgerPoint base = new LedgerPoint(1, new byte[32]);
    SnapshotUtxoStores.RawBaseFactory factory =
        new SnapshotUtxoStores.RawBaseFactory() {
          @Override
          public RawUtxoStore fromTables(Path ignored, int networkId, Path utxoDir)
              throws IOException {
            return RawUtxoStore.build(utxoDir, List.<RawUtxoStore.Entry>of().iterator());
          }

          @Override
          public RawUtxoStore fromGenesis(Path genesis, Path utxoDir) {
            throw new AssertionError("tables-backed test must not use genesis");
          }
        };

    try (SnapshotUtxoStores.Stores stores =
        SnapshotUtxoStores.build(dbDir, tables, 0, null, base, base, factory)) {
      assertNotNull(stores.rawUtxo());
      assertNotNull(stores.snapshotUtxo());
    }

    try (SnapshotUtxoStores.Stores reopened =
        SnapshotUtxoStores.build(dbDir, tables, 0, null, base, base, factory)) {
      assertNotNull(reopened.rawUtxo());
      assertNotNull(reopened.snapshotUtxo());
    }
  }

  @Test
  void stableRawBaseCacheCanBeReusedAcrossIsolatedScratchOverlays(@TempDir Path root)
      throws Exception {
    Path tables = Files.write(root.resolve("tables"), new byte[] {1});
    Path baseCache = root.resolve("base-cache");
    LedgerPoint base = new LedgerPoint(1, new byte[32]);
    AtomicInteger builds = new AtomicInteger();
    SnapshotUtxoStores.RawBaseFactory factory =
        new SnapshotUtxoStores.RawBaseFactory() {
          @Override
          public RawUtxoStore fromTables(Path ignored, int networkId, Path utxoDir)
              throws IOException {
            builds.incrementAndGet();
            return RawUtxoStore.build(utxoDir, List.<RawUtxoStore.Entry>of().iterator());
          }

          @Override
          public RawUtxoStore fromGenesis(Path genesis, Path utxoDir) {
            throw new AssertionError("tables-backed test must not use genesis");
          }
        };

    try (SnapshotUtxoStores.Stores ignored =
        SnapshotUtxoStores.build(
            root.resolve("run-one"), baseCache, tables, 0, null, base, base, factory)) {
      assertTrue(Files.isRegularFile(baseCache.resolve("utxo.idx")));
      assertTrue(Files.isDirectory(root.resolve("run-one/utxo-overlay-lsm")));
    }
    try (SnapshotUtxoStores.Stores ignored =
        SnapshotUtxoStores.build(
            root.resolve("run-two"), baseCache, tables, 0, null, base, base, factory)) {
      assertTrue(Files.isDirectory(root.resolve("run-two/utxo-overlay-lsm")));
    }

    assertEquals(1, builds.get());
  }

  @Test
  void separateRawBaseCacheRejectsASymbolicLinkBeforeWriting(@TempDir Path root) throws Exception {
    Path tables = Files.write(root.resolve("tables"), new byte[] {1});
    Path outside = Files.createDirectory(root.resolve("outside"));
    Path baseCache = root.resolve("base-cache");
    Files.createSymbolicLink(baseCache, outside);
    LedgerPoint base = new LedgerPoint(1, new byte[32]);

    assertThrows(
        IllegalArgumentException.class,
        () ->
            SnapshotUtxoStores.build(
                root.resolve("run"),
                baseCache,
                tables,
                0,
                null,
                base,
                base,
                new RejectingBaseFactory()));
    assertFalse(Files.exists(outside.resolve("utxo.idx")));
  }

  @Test
  void separateRawBaseCacheRejectsLinkedChildrenBeforeTruncatingTargets(@TempDir Path root)
      throws Exception {
    LedgerPoint base = new LedgerPoint(1, new byte[32]);
    for (String child : List.of("utxo.idx", "utxo.dat")) {
      Path fixture = Files.createDirectory(root.resolve(child.replace('.', '-')));
      Path tables = Files.write(fixture.resolve("tables"), new byte[] {1});
      Path baseCache = Files.createDirectory(fixture.resolve("base-cache"));
      Path outside = Files.write(fixture.resolve("outside"), new byte[] {9, 8, 7});
      Files.createSymbolicLink(baseCache.resolve(child), outside);

      assertThrows(
          IllegalArgumentException.class,
          () ->
              SnapshotUtxoStores.build(
                  fixture.resolve("run"),
                  baseCache,
                  tables,
                  0,
                  null,
                  base,
                  base,
                  new RejectingBaseFactory()));
      assertArrayEquals(new byte[] {9, 8, 7}, Files.readAllBytes(outside));
    }
  }

  @Test
  void separateRawBaseCacheRejectsUnexpectedChildren(@TempDir Path root) throws Exception {
    Path tables = Files.write(root.resolve("tables"), new byte[] {1});
    Path baseCache = Files.createDirectory(root.resolve("base-cache"));
    Files.write(baseCache.resolve("unexpected"), new byte[] {9, 8, 7});
    LedgerPoint base = new LedgerPoint(1, new byte[32]);

    assertThrows(
        IllegalArgumentException.class,
        () ->
            SnapshotUtxoStores.build(
                root.resolve("run"),
                baseCache,
                tables,
                0,
                null,
                base,
                base,
                new RejectingBaseFactory()));
  }

  private static final class RejectingBaseFactory implements SnapshotUtxoStores.RawBaseFactory {

    @Override
    public RawUtxoStore fromTables(Path tablesFile, int networkId, Path utxoDir)
        throws IOException {
      throw new AssertionError("pure relay must not build a tables base");
    }

    @Override
    public RawUtxoStore fromGenesis(Path shelleyGenesisFile, Path utxoDir) throws IOException {
      throw new AssertionError("pure relay must not build a genesis base");
    }
  }
}
