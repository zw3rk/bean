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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.backend.IndexBackend;
import com.zw3rk.bean.index.backend.LsmBackendFactory;
import com.zw3rk.bean.index.backend.ProjectionBundleStore;
import com.zw3rk.bean.index.backend.ProjectionSnapshot;
import com.zw3rk.bean.index.dex.DexPoolTracker;
import com.zw3rk.bean.index.dex.DexRegistry;
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class BeanIndexLsmBuildTest {

  @Test
  void lsmBuildCliWritesProjectionBundleAtBuiltTip(@TempDir Path dir) throws Exception {
    Path immutable = dir.resolve("immutable");
    byte[] block = Files.readAllBytes(txBlockFixture());
    try (ImmutableDb db = new ImmutableDb(immutable)) {
      db.append(1, 1000, Fixtures.hash32(0x5A), new byte[] {1}, block);
    }

    Path lsm = dir.resolve("lsm");
    BeanIndexMain.main(
        new String[] {
          "--backend=lsm",
          "--build",
          "--lsm-dir=" + lsm,
          "--immutabledb=" + immutable,
          "--network=preview"
        });

    Properties rootManifest = loadProperties(lsm.resolve(LsmBackendFactory.MANIFEST));
    Path projectionDir = lsm.resolve(LsmBackendFactory.PROJECTIONS_DIR);
    Properties projectionManifest =
        loadProperties(projectionDir.resolve(LsmBackendFactory.PROJECTIONS_MANIFEST));
    assertEquals("preview", rootManifest.getProperty("network"));
    assertEquals(immutable.toString(), rootManifest.getProperty("immutableDb"));
    assertEquals("1000", rootManifest.getProperty("tipSlot"));
    assertEquals("4", rootManifest.getProperty("projection.count"));
    assertEquals(rootManifest.getProperty("tipSlot"), projectionManifest.getProperty("tipSlot"));

    List<ProjectionSnapshot> snapshots =
        List.of(
            snapshot(rootManifest, 0),
            snapshot(rootManifest, 1),
            snapshot(rootManifest, 2),
            snapshot(rootManifest, 3));
    for (ProjectionSnapshot snapshot : snapshots) {
      assertEquals(Fixtures.point(1000, 0x5A), snapshot.tip());
      assertTrue(Files.size(snapshot.resolveUnder(projectionDir)) > 0);
    }
    assertEquals(
        Fixtures.point(1000, 0x5A),
        ProjectionBundleStore.readBundle(projectionDir, snapshots).tip());

    try (IndexBackend backend = new LsmBackendFactory().open(Map.of("--lsm-dir", lsm.toString()))) {
      assertTrue(backend.projections().complete());
      assertEquals(Fixtures.point(1000, 0x5A), backend.settledTip().orElseThrow());
      assertTrue(backend.liveIndex().matchCount() > 0);
    }
  }

  @Test
  void writesCompleteProjectionBundleAndManifestAtBaseTip(@TempDir Path dir) throws Exception {
    IngestBlock block = new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of());
    HandleIndex handles = new HandleIndex();
    DexPoolTracker dexPools =
        new DexPoolTracker(DexRegistry.empty(), InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    DexTradeTracker dexTrades =
        new DexTradeTracker(DexRegistry.empty(), InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    LedgerProjection ledger = new LedgerProjection();

    try (OffHeapIndex index = new OffHeapIndex(dir, 4096)) {
      index.apply(block);
      handles.apply(block);
      dexPools.apply(block);
      dexTrades.apply(block);
      ledger.apply(block);
      index.compact();

      BeanIndexMain.LsmBuildArtifacts artifacts =
          BeanIndexMain.writeLsmBuildArtifacts(
              dir, "preview", "/tmp/immutable", index, handles, dexPools, dexTrades, ledger);

      assertEquals(block.point(), artifacts.tip());
      assertEquals(4, artifacts.projectionSnapshots().size());
      assertEquals(
          Set.of(
              ProjectionBundleStore.HANDLE,
              ProjectionBundleStore.DEX_POOLS,
              ProjectionBundleStore.DEX_TRADES,
              ProjectionBundleStore.LEDGER),
          artifacts.projectionSnapshots().stream()
              .map(ProjectionSnapshot::name)
              .collect(Collectors.toUnmodifiableSet()));
    }

    Path projectionDir = dir.resolve(LsmBackendFactory.PROJECTIONS_DIR);
    Properties rootManifest = loadProperties(dir.resolve(LsmBackendFactory.MANIFEST));
    Properties projectionManifest =
        loadProperties(projectionDir.resolve(LsmBackendFactory.PROJECTIONS_MANIFEST));
    assertEquals("preview", rootManifest.getProperty("network"));
    assertEquals("/tmp/immutable", rootManifest.getProperty("immutableDb"));
    assertEquals("100", rootManifest.getProperty("tipSlot"));
    assertEquals("4", rootManifest.getProperty("projection.count"));
    assertEquals(
        rootManifest.getProperty("projection.0.sha256"),
        projectionManifest.getProperty("projection.0.sha256"));

    for (int i = 0; i < 4; i++) {
      assertEquals("100", rootManifest.getProperty("projection." + i + ".tipSlot"));
      Path projectionFile =
          projectionDir.resolve(rootManifest.getProperty("projection." + i + ".path"));
      assertTrue(Files.isRegularFile(projectionFile));
      assertTrue(Files.size(projectionFile) > 0);
    }

    List<ProjectionSnapshot> snapshots =
        List.of(
            snapshot(rootManifest, 0),
            snapshot(rootManifest, 1),
            snapshot(rootManifest, 2),
            snapshot(rootManifest, 3));
    assertEquals(blockTip(), ProjectionBundleStore.readBundle(projectionDir, snapshots).tip());

    try (IndexBackend backend = new LsmBackendFactory().open(Map.of("--lsm-dir", dir.toString()))) {
      assertTrue(backend.projections().complete());
      assertEquals(blockTip(), backend.settledTip().orElseThrow());
    }
  }

  @Test
  void rejectsProjectionTipMismatchBeforeWritingManifest(@TempDir Path dir) throws Exception {
    IngestBlock baseBlock = new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of());
    IngestBlock projectionBlock = new IngestBlock(Fixtures.point(101, 0xA2), 2, List.of());
    HandleIndex handles = new HandleIndex();
    DexPoolTracker dexPools =
        new DexPoolTracker(DexRegistry.empty(), InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    DexTradeTracker dexTrades =
        new DexTradeTracker(DexRegistry.empty(), InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
    LedgerProjection ledger = new LedgerProjection();

    try (OffHeapIndex index = new OffHeapIndex(dir, 4096)) {
      index.apply(baseBlock);
      handles.apply(projectionBlock);
      dexPools.apply(projectionBlock);
      dexTrades.apply(projectionBlock);
      ledger.apply(projectionBlock);
      index.compact();

      assertThrows(
          IllegalStateException.class,
          () ->
              BeanIndexMain.writeLsmBuildArtifacts(
                  dir, "preview", "/tmp/immutable", index, handles, dexPools, dexTrades, ledger));
    }

    assertFalse(Files.exists(dir.resolve(LsmBackendFactory.MANIFEST)));
    assertFalse(Files.exists(dir.resolve(LsmBackendFactory.PROJECTIONS_DIR)));
  }

  private static Properties loadProperties(Path file) throws Exception {
    Properties properties = new Properties();
    try (var in = Files.newInputStream(file)) {
      properties.load(in);
    }
    return properties;
  }

  private static ProjectionSnapshot snapshot(Properties manifest, int i) {
    String prefix = "projection." + i + ".";
    return new ProjectionSnapshot(
        manifest.getProperty(prefix + "name"),
        Integer.parseInt(manifest.getProperty(prefix + "version")),
        new IndexPoint(
            Long.parseLong(manifest.getProperty(prefix + "tipSlot")),
            java.util.HexFormat.of().parseHex(manifest.getProperty(prefix + "tipHash"))),
        manifest.getProperty(prefix + "sha256"),
        manifest.getProperty(prefix + "path"));
  }

  private static IndexPoint blockTip() {
    return Fixtures.point(100, 0xA1);
  }

  private static Path txBlockFixture() {
    Path rootRelative = Path.of("node-app/src/test/resources/block/preview-conway-block-txs.cbor");
    if (Files.isRegularFile(rootRelative)) {
      return rootRelative;
    }
    Path moduleRelative =
        Path.of("../node-app/src/test/resources/block/preview-conway-block-txs.cbor");
    if (Files.isRegularFile(moduleRelative)) {
      return moduleRelative;
    }
    throw new IllegalStateException("missing preview-conway-block-txs.cbor fixture");
  }
}
