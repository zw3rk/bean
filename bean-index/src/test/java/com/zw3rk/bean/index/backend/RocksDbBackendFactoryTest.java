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
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.RocksDbIndex;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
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
  void rejectsProjectionManifestTipMismatch(@TempDir Path dir) throws Exception {
    buildRocksDbBase(dir);
    RocksDbBackendFactory.writeProjectionBundle(
        dir, "preview", "/immutable", Fixtures.point(100, 0xA1), ProjectionBundleStoreTest.bundle());
    Path manifest =
        dir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR)
            .resolve(RocksDbBackendFactory.PROJECTIONS_MANIFEST);
    String text = Files.readString(manifest).replace("tipSlot=100", "tipSlot=200");
    Files.writeString(manifest, text);

    assertThrows(
        IllegalStateException.class,
        () -> new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", dir.toString())));
  }

  private static void buildRocksDbBase(Path dir) throws Exception {
    try (RocksDbIndex index = RocksDbIndex.open(dir)) {
      index.apply(new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of()));
    }
  }
}
