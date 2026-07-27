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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.cnt.Cip26Entry;
import com.zw3rk.bean.index.cnt.Cip26Registry;
import com.zw3rk.bean.index.cnt.CntAssetRows;
import com.zw3rk.bean.index.projection.ProjectionContext;
import com.zw3rk.bean.index.projection.ProjectionRow;
import com.zw3rk.bean.index.projection.ProjectionTableSpecs;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Snapshot projection contract for {@code sentry.cnt_asset}. */
final class CntAssetSnapshotProjectionTest {

  @Test
  void queryIndexSnapshotEmitsPositiveSupplyRowsThroughProjectionSink() {
    AssetId bean = Fixtures.asset(0x0A, "BEAN");
    AssetId burned = Fixtures.asset(0x0B, "BURNED");
    InMemoryIndex index = new InMemoryIndex();
    index.apply(blockMinting(100, 0xA1, 1, bean, 7));
    index.apply(blockMinting(200, 0xA2, 2, burned, 5));
    index.apply(blockMinting(300, 0xA3, 3, burned, -5));
    Cip26Registry cip26 =
        new Cip26Registry()
            .register(
                new Cip26Entry(
                    Cip26Registry.subjectOf(KalxasFixtures.asset(bean)),
                    "Bean Token",
                    "BEAN",
                    6,
                    null,
                    null,
                    null));
    List<ProjectionRow> rows = new ArrayList<>();

    int emitted =
        CntAssetSnapshotProjection.emitFromQueryIndex(
            ProjectionContext.of("mainnet", index), cip26, rows::add);

    assertEquals(1, emitted);
    assertEquals(1, rows.size());
    assertEquals(ProjectionTableSpecs.CNT_ASSET, rows.getFirst().table());
    assertEquals(
        CntAssetRows.row("mainnet", index, KalxasFixtures.asset(bean), cip26),
        rows.getFirst().jsonLine());
    assertTrue(rows.getFirst().jsonLine().contains("\"ticker\":\"BEAN\""));
    assertTrue(rows.getFirst().jsonLine().contains("\"holder_count\":1"));
  }

  @Test
  void snapshotRunnerCanDriveCntAssetProjection() {
    AssetId bean = Fixtures.asset(0x0A, "BEAN");
    InMemoryIndex index = new InMemoryIndex();
    index.apply(blockMinting(100, 0xA1, 1, bean, 7));
    List<ProjectionRow> rows = new ArrayList<>();

    com.zw3rk.bean.index.projection.ProjectionRunners.runSnapshot(
        ProjectionContext.of("mainnet", index),
        rows::add,
        new CntAssetSnapshotProjection(new Cip26Registry()));

    assertEquals(1, rows.size());
    assertEquals(ProjectionTableSpecs.CNT_ASSET, rows.getFirst().table());
    assertTrue(rows.getFirst().jsonLine().contains("\"ticker\":\"\""));
  }

  @Test
  void offHeapSnapshotEmitsCompatibleRowsAndCleansHolderWorkDir(@TempDir Path dir)
      throws Exception {
    AssetId bean = Fixtures.asset(0x0A, "BEAN");
    Cip26Registry cip26 =
        new Cip26Registry()
            .register(
                new Cip26Entry(
                    Cip26Registry.subjectOf(KalxasFixtures.asset(bean)),
                    "Bean Token",
                    "BEAN",
                    6,
                    null,
                    null,
                    null));
    Path workDir = dir.resolve("holders");
    List<ProjectionRow> rows = new ArrayList<>();

    try (OffHeapIndex index = oneAssetOffHeapIndex(dir.resolve("index"), bean)) {
      int emitted =
          CntAssetSnapshotProjection.emitFromOffHeap(
              "mainnet", index, cip26, rows::add, workDir);

      assertEquals(1, emitted);
      assertEquals(1, rows.size());
      assertEquals(ProjectionTableSpecs.CNT_ASSET, rows.getFirst().table());
      assertEquals(
          CntAssetRows.row("mainnet", index, KalxasFixtures.asset(bean), cip26),
          rows.getFirst().jsonLine());
    }
    assertTrue(Files.notExists(workDir), "holder work dir is removed after success");
  }

  @Test
  void offHeapSnapshotCleansHolderWorkDirWhenSinkFails(@TempDir Path dir) throws Exception {
    AssetId bean = Fixtures.asset(0x0A, "BEAN");
    Path workDir = dir.resolve("holders");

    try (OffHeapIndex index = oneAssetOffHeapIndex(dir.resolve("index"), bean)) {
      try {
        CntAssetSnapshotProjection.emitFromOffHeap(
            "mainnet",
            index,
            new Cip26Registry(),
            row -> {
              throw new IllegalStateException("boom");
            },
            workDir);
      } catch (IllegalStateException expected) {
        assertEquals("boom", expected.getMessage());
      }
    }
    assertTrue(Files.notExists(workDir), "holder work dir is removed after sink failure");
  }

  private static IngestBlock blockMinting(
      long slot, int hash, long blockNo, AssetId asset, long quantity) {
    return new IngestBlock(
        Fixtures.point(slot, hash),
        blockNo,
        List.of(
            Fixtures.btx(
                Fixtures.txMint(
                    hash,
                    List.of(),
                    quantity > 0
                        ? List.of(
                            Fixtures.assetOut(
                                Fixtures.baseAddress(hash, hash + 1),
                                2_000_000L,
                                Fixtures.oneAsset(asset, quantity)))
                        : List.of(),
                    Fixtures.oneAsset(asset, quantity)))));
  }

  private static OffHeapIndex oneAssetOffHeapIndex(Path indexDir, AssetId asset)
      throws IOException {
    OffHeapIndex index = new OffHeapIndex(indexDir, 4096, 10);
    index.apply(blockMinting(100, 0xA1, 1, asset, 7));
    index.compact();
    return index;
  }
}
