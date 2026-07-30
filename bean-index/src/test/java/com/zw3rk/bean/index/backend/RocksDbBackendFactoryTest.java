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
package com.zw3rk.bean.index.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.HandleIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.RocksDbIndex;
import com.zw3rk.bean.index.cnt.AdaHandle;
import com.zw3rk.bean.index.dex.DexPoolTracker;
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RocksDbBackendFactoryTest {

  @Test
  void emptyRocksDbCanOpenWithoutProjectionBundle(@TempDir Path dir) throws Exception {
    try (IndexBackend backend =
        new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", dir.toString()))) {
      assertEquals("rocksdb", backend.capabilities().name());
      assertTrue(backend.projections().bundle().isEmpty());
      assertTrue(backend.liveIndex().tip().isEmpty());
    }
  }

  @Test
  void nonEmptyRocksDbRejectsMissingProjectionBundleUnlessOverrideIsSet(@TempDir Path dir)
      throws Exception {
    buildRocksDbBase(dir);

    assertThrows(
        IllegalStateException.class,
        () -> new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", dir.toString())));

    try (IndexBackend backend =
        new RocksDbBackendFactory()
            .open(Map.of("--rocksdb-dir", dir.toString(), "--allow-missing-projections", ""))) {
      assertEquals("rocksdb", backend.capabilities().name());
      assertTrue(backend.projections().bundle().isEmpty());
      assertEquals(Fixtures.point(100, 0xA1), backend.settledTip().orElseThrow());
    }
  }

  @Test
  void opensProjectionBundleWhoseTipMatchesRocksDbTip(@TempDir Path dir) throws Exception {
    buildRocksDbBase(dir);
    ProjectionBundleStore.Bundle bundle = ProjectionBundleStoreTest.bundle();
    List<ProjectionSnapshot> snapshots =
        RocksDbBackendFactory.writeProjectionBundle(
            dir, "preview", "/immutable", Fixtures.point(100, 0xA1), bundle);

    try (IndexBackend backend =
        new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", dir.toString()))) {
      assertTrue(backend.projections().complete());
      assertEquals(snapshots, backend.projections().snapshots());
      assertEquals(bundle.tip(), backend.projections().bundle().orElseThrow().tip());
    }
  }

  @Test
  void partialCheckpointSnapshotWriteKeepsPreviousManifestBundleUsable(@TempDir Path dir)
      throws Exception {
    buildRocksDbBase(dir);
    ProjectionBundleStore.Bundle original = emptyBundleAt(Fixtures.point(100, 0xA1));
    List<ProjectionSnapshot> originalSnapshots =
        RocksDbBackendFactory.writeProjectionBundle(
            dir, "preview", "/immutable", Fixtures.point(100, 0xA1), original);
    Path projections = dir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR);
    Path staged = dir.resolve("staged-checkpoint");
    ProjectionBundleStore.Bundle candidate = ProjectionBundleStoreTest.bundle();
    List<ProjectionSnapshot> candidateSnapshots =
        ProjectionBundleStore.writeBundle(staged, candidate);

    ProjectionSnapshot partial = candidateSnapshots.getFirst();
    Files.copy(
        staged.resolve(partial.path()),
        projections.resolve(partial.path()),
        StandardCopyOption.REPLACE_EXISTING);

    try (IndexBackend backend =
        new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", dir.toString()))) {
      assertTrue(backend.projections().complete());
      assertEquals(originalSnapshots, backend.projections().snapshots());
      assertTrue(backend.projections().bundle().orElseThrow().handles().history().isEmpty());
    }
  }

  @Test
  void rejectsProjectionManifestTipBehindIndexWhenNoImmutabledb(@TempDir Path dir)
      throws Exception {
    buildRocksDbBase(
        dir,
        new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of()),
        new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of()));
    RocksDbBackendFactory.writeProjectionBundle(
        dir,
        "preview",
        "/immutable",
        Fixtures.point(100, 0xA1),
        emptyBundleAt(Fixtures.point(100, 0xA1)));

    assertThrows(
        IllegalStateException.class,
        () -> new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", dir.toString())));
  }

  @Test
  void rejectsStaleProjectionManifestWhenImmutabledbCannotReplay(@TempDir Path dir)
      throws Exception {
    buildRocksDbBase(
        dir,
        new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of()),
        new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of()));
    RocksDbBackendFactory.writeProjectionBundle(
        dir,
        "preview",
        "/immutable",
        Fixtures.point(100, 0xA1),
        emptyBundleAt(Fixtures.point(100, 0xA1)));

    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () ->
                new RocksDbBackendFactory()
                    .open(
                        Map.of(
                            "--rocksdb-dir",
                            dir.toString(),
                            "--immutabledb",
                            dir.resolve("empty-immutable").toString())));
    assertTrue(failure.getMessage().contains("cannot replay stale RocksDB projection bundle"));
    assertEquals(SettledBlockReader.InvalidStoreRootException.class, failure.getCause().getClass());
  }

  @Test
  void stillValidatesProjectionSnapshotIntegrityBeforeRepair(@TempDir Path dir) throws Exception {
    buildRocksDbBase(
        dir,
        new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of()),
        new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of()));
    List<ProjectionSnapshot> snapshots =
        RocksDbBackendFactory.writeProjectionBundle(
            dir,
            "preview",
            "/immutable",
            Fixtures.point(100, 0xA1),
            emptyBundleAt(Fixtures.point(100, 0xA1)));
    Path projections = dir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR);
    Files.write(snapshots.get(0).resolveUnder(projections), new byte[] {9});

    assertThrows(
        IllegalStateException.class,
        () ->
            new RocksDbBackendFactory()
                .open(
                    Map.of(
                        "--rocksdb-dir",
                        dir.toString(),
                        "--immutabledb",
                        dir.resolve("immutable").toString())));
  }

  private static void buildRocksDbBase(Path dir) throws Exception {
    buildRocksDbBase(dir, new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of()));
  }

  private static void buildRocksDbBase(Path dir, IngestBlock... blocks) throws Exception {
    try (RocksDbIndex index = RocksDbIndex.open(dir)) {
      for (IngestBlock block : blocks) {
        index.apply(block);
      }
    }
  }

  private static ProjectionBundleStore.Bundle emptyBundleAt(IndexPoint tip) {
    return new ProjectionBundleStore.Bundle(
        new HandleIndex.Snapshot(AdaHandle.allPolicies(), tip, Map.of()),
        new DexPoolTracker.Snapshot(tip, Map.of()),
        new DexTradeTracker.Snapshot(tip, Map.of(), Map.of(), Map.of()),
        new LedgerProjection.Snapshot(
            tip,
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Set.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            GovState.EMPTY));
  }
}
