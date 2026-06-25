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
import com.zw3rk.bean.index.OffHeapIndex;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LsmBackendFactoryTest {

  @Test
  void rejectsMissingProjectionBundleUnlessDevelopmentOverrideIsSet(@TempDir Path dir)
      throws Exception {
    buildBase(dir);
    LsmBackendFactory factory = new LsmBackendFactory();

    assertThrows(
        IllegalStateException.class, () -> factory.open(Map.of("--lsm-dir", dir.toString())));

    try (IndexBackend backend =
        factory.open(
            Map.of("--lsm-dir", dir.toString(), "--allow-missing-projections", ""))) {
      assertEquals("lsm", backend.capabilities().name());
      assertTrue(backend.settledTip().isPresent());
    }
  }

  @Test
  void rejectsManifestTipMismatch(@TempDir Path dir) throws Exception {
    buildBase(dir);
    LsmBackendFactory.writeManifest(dir, "preview", "/immutable", Fixtures.point(200, 0xB2));

    assertThrows(
        IllegalStateException.class,
        () -> new LsmBackendFactory().open(Map.of("--lsm-dir", dir.toString())));
  }

  @Test
  void rejectsEmptyProjectionBundleUnlessDevelopmentOverrideIsSet(@TempDir Path dir)
      throws Exception {
    buildBase(dir);
    LsmBackendFactory.writeManifest(dir, "preview", "/immutable", Fixtures.point(100, 0xA1));

    assertThrows(
        IllegalStateException.class,
        () -> new LsmBackendFactory().open(Map.of("--lsm-dir", dir.toString())));

    try (IndexBackend backend =
        new LsmBackendFactory()
            .open(Map.of("--lsm-dir", dir.toString(), "--allow-missing-projections", ""))) {
      assertTrue(backend.projections().bundle().isEmpty());
      assertEquals(Fixtures.point(100, 0xA1), backend.settledTip().orElseThrow());
    }
  }

  @Test
  void opensWhenListedProjectionSnapshotMatchesManifest(@TempDir Path dir) throws Exception {
    buildBase(dir);
    Path projections = Files.createDirectories(dir.resolve(LsmBackendFactory.PROJECTIONS_DIR));
    List<ProjectionSnapshot> snapshots =
        ProjectionBundleStore.writeBundle(projections, ProjectionBundleStoreTest.bundle());
    LsmBackendFactory.writeManifest(
        dir, "preview", "/immutable", Fixtures.point(100, 0xA1), snapshots);

    try (IndexBackend backend =
        new LsmBackendFactory().open(Map.of("--lsm-dir", dir.toString()))) {
      assertTrue(backend.projections().complete());
      assertEquals(snapshots, backend.projections().snapshots());
      assertTrue(backend.projections().bundle().isPresent());
      assertEquals(Fixtures.point(100, 0xA1), backend.projections().bundle().orElseThrow().tip());
    }
  }

  @Test
  void rejectsMissingListedProjectionSnapshot(@TempDir Path dir) throws Exception {
    buildBase(dir);
    Path projections = Files.createDirectories(dir.resolve(LsmBackendFactory.PROJECTIONS_DIR));
    List<ProjectionSnapshot> snapshots =
        ProjectionBundleStore.writeBundle(projections, ProjectionBundleStoreTest.bundle());
    LsmBackendFactory.writeManifest(
        dir, "preview", "/immutable", Fixtures.point(100, 0xA1), snapshots);
    Files.delete(snapshots.get(0).resolveUnder(projections));

    assertThrows(
        IllegalStateException.class,
        () -> new LsmBackendFactory().open(Map.of("--lsm-dir", dir.toString())));
  }

  @Test
  void rejectsHashMismatchedProjectionSnapshot(@TempDir Path dir) throws Exception {
    buildBase(dir);
    Path projections = Files.createDirectories(dir.resolve(LsmBackendFactory.PROJECTIONS_DIR));
    List<ProjectionSnapshot> snapshots =
        ProjectionBundleStore.writeBundle(projections, ProjectionBundleStoreTest.bundle());
    LsmBackendFactory.writeManifest(
        dir, "preview", "/immutable", Fixtures.point(100, 0xA1), snapshots);
    Files.write(snapshots.get(0).resolveUnder(projections), new byte[] {9});

    assertThrows(
        IllegalStateException.class,
        () -> new LsmBackendFactory().open(Map.of("--lsm-dir", dir.toString())));
  }

  @Test
  void rejectsVersionIncompatibleProjectionSnapshot(@TempDir Path dir) throws Exception {
    buildBase(dir);
    Path projections = Files.createDirectories(dir.resolve(LsmBackendFactory.PROJECTIONS_DIR));
    List<ProjectionSnapshot> snapshots =
        ProjectionBundleStore.writeBundle(projections, ProjectionBundleStoreTest.bundle());
    LsmBackendFactory.writeManifest(
        dir, "preview", "/immutable", Fixtures.point(100, 0xA1), snapshots);
    rewriteManifestProperty(dir.resolve(LsmBackendFactory.MANIFEST), "projection.0.version", "0");

    assertThrows(
        RuntimeException.class,
        () -> new LsmBackendFactory().open(Map.of("--lsm-dir", dir.toString())));
  }

  @Test
  void rejectsTipMismatchedProjectionSnapshot(@TempDir Path dir) throws Exception {
    buildBase(dir);
    Path projections = Files.createDirectories(dir.resolve(LsmBackendFactory.PROJECTIONS_DIR));
    List<ProjectionSnapshot> snapshots =
        new java.util.ArrayList<>(
            ProjectionBundleStore.writeBundle(projections, ProjectionBundleStoreTest.bundle()));
    ProjectionSnapshot first = snapshots.get(0);
    snapshots.set(
        0,
        new ProjectionSnapshot(
            first.name(),
            first.version(),
            Fixtures.point(200, 0xB2),
            first.contentHash(),
            first.path()));
    LsmBackendFactory.writeManifest(
        dir, "preview", "/immutable", Fixtures.point(100, 0xA1), snapshots);

    assertThrows(
        IllegalStateException.class,
        () -> new LsmBackendFactory().open(Map.of("--lsm-dir", dir.toString())));
  }

  private static void buildBase(Path dir) throws IOException {
    try (OffHeapIndex index = new OffHeapIndex(dir, 4096)) {
      index.apply(new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of()));
      index.compact();
    }
  }

  private static void rewriteManifestProperty(Path manifest, String key, String value)
      throws IOException {
    Properties properties = new Properties();
    try (var in = Files.newInputStream(manifest)) {
      properties.load(in);
    }
    properties.setProperty(key, value);
    try (OutputStream out = Files.newOutputStream(manifest)) {
      properties.store(out, "test");
    }
  }
}
