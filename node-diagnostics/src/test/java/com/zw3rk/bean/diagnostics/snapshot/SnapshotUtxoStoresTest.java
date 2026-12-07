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
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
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

  /**
   * AD158: an IOException while opening/creating the overlay (here the overlay path is a regular
   * file) must still close the already-opened raw base store; (+) the normal build path is covered
   * by the neighbouring tests, (-) the failure propagates, (regression) the raw base is released.
   */
  @Test
  void ad158_overlayIOExceptionClosesTheRawBase(@TempDir Path dbDir) throws Exception {
    Path tables = Files.write(dbDir.resolve("tables"), new byte[] {1});
    Files.write(dbDir.resolve("utxo-overlay-lsm"), new byte[] {1}); // a file where a dir belongs
    LedgerPoint base = new LedgerPoint(1, new byte[32]);
    List<RawUtxoStore> built = new ArrayList<>();
    SnapshotUtxoStores.RawBaseFactory factory =
        new SnapshotUtxoStores.RawBaseFactory() {
          @Override
          public RawUtxoStore fromTables(Path ignored, int networkId, Path utxoDir)
              throws IOException {
            RawUtxoStore store =
                RawUtxoStore.build(
                    utxoDir,
                    List.of(new RawUtxoStore.Entry(new byte[32], 0, new byte[] {1})).iterator());
            built.add(store);
            return store;
          }

          @Override
          public RawUtxoStore fromGenesis(Path genesis, Path utxoDir) {
            throw new AssertionError("tables-backed test must not use genesis");
          }
        };

    assertThrows(
        IOException.class,
        () -> SnapshotUtxoStores.build(dbDir, tables, 0, null, base, base, factory));
    assertEquals(1, built.size());
    assertThrows(IllegalStateException.class, () -> built.get(0).get(new byte[32], 0));
  }

  /**
   * AD157: an oversized CURRENT is refused with an IOException (bounded read) instead of being
   * materialised in full; (+) a well-formed CURRENT is covered by the reuse tests.
   */
  @Test
  void ad157_oversizedCurrentIsRefusedBounded(@TempDir Path root) throws Exception {
    Path tables = Files.write(root.resolve("tables"), new byte[] {1});
    Path baseCache = root.resolve("base-cache");
    Files.createDirectories(baseCache);
    byte[] huge = new byte[1 << 20];
    java.util.Arrays.fill(huge, (byte) 'a');
    Files.write(baseCache.resolve(SnapshotGeneration.CURRENT), huge);
    LedgerPoint base = new LedgerPoint(1, new byte[32]);
    SnapshotUtxoStores.RawBaseFactory factory =
        new SnapshotUtxoStores.RawBaseFactory() {
          @Override
          public RawUtxoStore fromTables(Path ignored, int networkId, Path utxoDir) {
            throw new AssertionError("must be refused before any build");
          }

          @Override
          public RawUtxoStore fromGenesis(Path genesis, Path utxoDir) {
            throw new AssertionError("tables-backed test must not use genesis");
          }
        };
    IOException e =
        assertThrows(
            IOException.class,
            () ->
                SnapshotUtxoStores.build(
                    root.resolve("run"), baseCache, tables, 0, null, base, base, factory));
    assertTrue(e.getMessage().contains("oversized"), e.getMessage());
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
      assertTrue(Files.isRegularFile(baseCache.resolve(SnapshotGeneration.CURRENT)));
      assertTrue(Files.isDirectory(baseCache.resolve(SnapshotGeneration.GENERATIONS)));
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
  void changedTablesRebuildEvenWhenTheirMtimeIsEqualOrOlder(@TempDir Path root) throws Exception {
    Path tables = Files.write(root.resolve("tables"), new byte[] {1});
    Path baseCache = root.resolve("base-cache");
    LedgerPoint base = new LedgerPoint(1, new byte[32]);
    AtomicInteger builds = new AtomicInteger();
    SnapshotUtxoStores.RawBaseFactory factory = countingEmptyFactory(builds);

    try (SnapshotUtxoStores.Stores ignored =
        SnapshotUtxoStores.build(
            root.resolve("run-one"), baseCache, tables, 0, null, base, base, factory)) {}

    FileTime original = Files.getLastModifiedTime(tables);
    Files.write(tables, new byte[] {2});
    Files.setLastModifiedTime(tables, FileTime.fromMillis(original.toMillis() - 10_000));
    try (SnapshotUtxoStores.Stores ignored =
        SnapshotUtxoStores.build(
            root.resolve("run-two"), baseCache, tables, 0, null, base, base, factory)) {}

    assertEquals(2, builds.get(), "content identity, not mtime, selects the raw generation");
  }

  @Test
  void sourceChangeDuringBuildDoesNotPublishAMixedGeneration(@TempDir Path root) throws Exception {
    Path tables = Files.write(root.resolve("tables"), new byte[] {1});
    Path baseCache = root.resolve("base-cache");
    LedgerPoint base = new LedgerPoint(1, new byte[32]);
    SnapshotUtxoStores.RawBaseFactory changingFactory =
        new SnapshotUtxoStores.RawBaseFactory() {
          @Override
          public RawUtxoStore fromTables(Path source, int networkId, Path utxoDir)
              throws IOException {
            RawUtxoStore store =
                RawUtxoStore.build(utxoDir, List.<RawUtxoStore.Entry>of().iterator());
            Files.write(source, new byte[] {2});
            return store;
          }

          @Override
          public RawUtxoStore fromGenesis(Path source, Path utxoDir) {
            throw new AssertionError("tables-backed test must not use genesis");
          }
        };

    IOException failure =
        assertThrows(
            IOException.class,
            () ->
                SnapshotUtxoStores.build(
                    root.resolve("run"), baseCache, tables, 0, null, base, base, changingFactory));

    assertTrue(failure.getMessage().contains("source changed"));
    assertFalse(Files.exists(baseCache.resolve(SnapshotGeneration.CURRENT)));
  }

  @Test
  void identicalGenerationFastReopensWithoutRebuilding(@TempDir Path root) throws Exception {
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

  @Test
  void overlayFromAnotherRawGenerationIsResetInsteadOfResumed(@TempDir Path root) throws Exception {
    Path tables = Files.write(root.resolve("tables"), new byte[] {1});
    Path dbDir = root.resolve("run");
    Path baseCache = root.resolve("base-cache");
    LedgerPoint base = new LedgerPoint(1, new byte[32]);
    AtomicInteger builds = new AtomicInteger();
    SnapshotUtxoStores.RawBaseFactory factory = countingEmptyFactory(builds);

    try (SnapshotUtxoStores.Stores first =
        SnapshotUtxoStores.build(dbDir, baseCache, tables, 0, null, base, base, factory)) {
      ((com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm) first.snapshotUtxo())
          .checkpointResume(base, false);
    }
    assertTrue(Files.isRegularFile(dbDir.resolve("utxo-overlay-lsm-point")));

    Files.write(tables, new byte[] {2});
    try (SnapshotUtxoStores.Stores second =
        SnapshotUtxoStores.build(dbDir, baseCache, tables, 0, null, base, base, factory)) {
      assertFalse(second.overlayResumed(), "a new base generation must get a fresh overlay");
      assertEquals(base, second.snapshotUtxo().appliedPoint().orElseThrow());
    }
    assertEquals(2, builds.get());
  }

  @Test
  void publicationFaultReopensOnlyTheOldOrTheNewCompleteGeneration(@TempDir Path root)
      throws Exception {
    Path tables = Files.write(root.resolve("tables"), new byte[] {1});
    Path baseCache = root.resolve("base-cache");
    LedgerPoint base = new LedgerPoint(1, new byte[32]);
    AtomicInteger builds = new AtomicInteger();
    SnapshotUtxoStores.RawBaseFactory factory = contentFactory(builds);

    try (SnapshotUtxoStores.Stores first =
        SnapshotUtxoStores.build(
            root.resolve("run-a"), baseCache, tables, 0, null, base, base, factory)) {
      assertArrayEquals(new byte[] {1}, first.rawUtxo().get(new byte[32], 0).orElseThrow());
    }
    String oldIdentity = Files.readString(baseCache.resolve(SnapshotGeneration.CURRENT));

    Files.write(tables, new byte[] {2});
    assertThrows(
        SimulatedCrash.class,
        () ->
            SnapshotUtxoStores.build(
                root.resolve("run-before-select"),
                baseCache,
                tables,
                0,
                null,
                base,
                base,
                factory,
                point -> {
                  if (point == SnapshotGeneration.FaultPoint.AFTER_GENERATION_PUBLISH) {
                    throw new SimulatedCrash();
                  }
                }));
    assertEquals(oldIdentity, Files.readString(baseCache.resolve(SnapshotGeneration.CURRENT)));

    Files.write(tables, new byte[] {1});
    try (SnapshotUtxoStores.Stores reopenedOld =
        SnapshotUtxoStores.build(
            root.resolve("run-old"), baseCache, tables, 0, null, base, base, factory)) {
      assertArrayEquals(new byte[] {1}, reopenedOld.rawUtxo().get(new byte[32], 0).orElseThrow());
    }

    Files.write(tables, new byte[] {2});
    assertThrows(
        SimulatedCrash.class,
        () ->
            SnapshotUtxoStores.build(
                root.resolve("run-after-select"),
                baseCache,
                tables,
                0,
                null,
                base,
                base,
                factory,
                point -> {
                  if (point == SnapshotGeneration.FaultPoint.AFTER_SELECTION_PUBLISH) {
                    throw new SimulatedCrash();
                  }
                }));
    assertFalse(
        oldIdentity.equals(Files.readString(baseCache.resolve(SnapshotGeneration.CURRENT))),
        "the new complete generation is authoritative after the atomic selection commit");
    int buildsAfterCommit = builds.get();
    try (SnapshotUtxoStores.Stores reopenedNew =
        SnapshotUtxoStores.build(
            root.resolve("run-new"), baseCache, tables, 0, null, base, base, factory)) {
      assertArrayEquals(new byte[] {2}, reopenedNew.rawUtxo().get(new byte[32], 0).orElseThrow());
    }
    assertEquals(
        buildsAfterCommit, builds.get(), "reopening the committed generation does not build");
  }

  @Test
  void orphanedSelectionTemporaryIsSweptBeforeStrictValidation(@TempDir Path root)
      throws Exception {
    Path tables = Files.write(root.resolve("tables"), new byte[] {1});
    Path baseCache = root.resolve("base-cache");
    LedgerPoint base = new LedgerPoint(1, new byte[32]);
    AtomicInteger builds = new AtomicInteger();
    SnapshotUtxoStores.RawBaseFactory factory = contentFactory(builds);

    try (SnapshotUtxoStores.Stores first =
        SnapshotUtxoStores.build(
            root.resolve("run-a"), baseCache, tables, 0, null, base, base, factory)) {
      assertArrayEquals(new byte[] {1}, first.rawUtxo().get(new byte[32], 0).orElseThrow());
    }
    byte[] selection = Files.readAllBytes(baseCache.resolve(SnapshotGeneration.CURRENT));
    Path orphan = Files.createTempFile(baseCache, SnapshotGeneration.CURRENT + ".", ".tmp");
    Files.writeString(orphan, "partial selection");

    try (SnapshotUtxoStores.Stores reopened =
        SnapshotUtxoStores.build(
            root.resolve("run-b"), baseCache, tables, 0, null, base, base, factory)) {
      assertArrayEquals(new byte[] {1}, reopened.rawUtxo().get(new byte[32], 0).orElseThrow());
    }
    assertFalse(Files.exists(orphan), "the interrupted selection temporary is removed");
    assertArrayEquals(
        selection,
        Files.readAllBytes(baseCache.resolve(SnapshotGeneration.CURRENT)),
        "recovery retains the last complete selection");
    assertEquals(1, builds.get(), "recovery reuses the selected complete generation");

    Files.write(baseCache.resolve("foo.dat"), new byte[] {9});
    assertThrows(
        IllegalArgumentException.class,
        () ->
            SnapshotUtxoStores.build(
                root.resolve("run-c"), baseCache, tables, 0, null, base, base, factory));
  }

  @Test
  void everyOrphanedSelectionTemporaryIsSweptBeforeOpening(@TempDir Path root) throws Exception {
    Path tables = Files.write(root.resolve("tables"), new byte[] {1});
    Path baseCache = root.resolve("base-cache");
    LedgerPoint base = new LedgerPoint(1, new byte[32]);
    AtomicInteger builds = new AtomicInteger();
    SnapshotUtxoStores.RawBaseFactory factory = contentFactory(builds);

    try (SnapshotUtxoStores.Stores ignored =
        SnapshotUtxoStores.build(
            root.resolve("run-a"), baseCache, tables, 0, null, base, base, factory)) {}
    List<Path> orphans = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      Path orphan = Files.createTempFile(baseCache, SnapshotGeneration.CURRENT + ".", ".tmp");
      Files.writeString(orphan, "partial selection " + i);
      orphans.add(orphan);
    }

    try (SnapshotUtxoStores.Stores reopened =
        SnapshotUtxoStores.build(
            root.resolve("run-b"), baseCache, tables, 0, null, base, base, factory)) {
      assertArrayEquals(new byte[] {1}, reopened.rawUtxo().get(new byte[32], 0).orElseThrow());
    }
    for (Path orphan : orphans) {
      assertFalse(Files.exists(orphan), "every interrupted selection temporary is removed");
    }
    assertEquals(1, builds.get(), "recovery still reuses the complete generation");
  }

  @Test
  void selectionTemporarySymlinkIsRejectedWithoutDeletingItsTarget(@TempDir Path root)
      throws Exception {
    Path tables = Files.write(root.resolve("tables"), new byte[] {1});
    Path baseCache = Files.createDirectory(root.resolve("base-cache"));
    Path target = Files.write(root.resolve("outside"), new byte[] {9, 8, 7});
    Path linkedTemporary = baseCache.resolve(SnapshotGeneration.CURRENT + ".123.tmp");
    Files.createSymbolicLink(linkedTemporary, target);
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
    assertTrue(Files.isSymbolicLink(linkedTemporary));
    assertArrayEquals(new byte[] {9, 8, 7}, Files.readAllBytes(target));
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

  private static SnapshotUtxoStores.RawBaseFactory contentFactory(AtomicInteger builds) {
    return new SnapshotUtxoStores.RawBaseFactory() {
      @Override
      public RawUtxoStore fromTables(Path tablesFile, int networkId, Path utxoDir)
          throws IOException {
        builds.incrementAndGet();
        byte[] value = Files.readAllBytes(tablesFile);
        return RawUtxoStore.build(
            utxoDir, List.of(new RawUtxoStore.Entry(new byte[32], 0, value)).iterator());
      }

      @Override
      public RawUtxoStore fromGenesis(Path shelleyGenesisFile, Path utxoDir) {
        throw new AssertionError("tables-backed test must not use genesis");
      }
    };
  }

  private static final class SimulatedCrash extends RuntimeException {}
}
