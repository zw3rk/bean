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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.cnt.Cip26Entry;
import com.zw3rk.bean.index.cnt.Cip26Registry;
import com.zw3rk.bean.index.projection.ProjectionContext;
import com.zw3rk.bean.index.projection.ProjectionRow;
import com.zw3rk.bean.index.projection.ProjectionTableSpecs;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Snapshot projection contract for {@code sentry.cnt_asset_metadata}. */
final class CntAssetMetadataSnapshotProjectionTest {

  @Test
  void queryIndexSnapshotEmitsCip25RowsWithMintProvenanceForPositiveSupplyAssets() {
    AssetId bean = Fixtures.asset(0x0A, "BEAN");
    AssetId burned = Fixtures.asset(0x0B, "BURNED");
    InMemoryIndex index = new InMemoryIndex();
    AssetMetadataProjection cip25 = new AssetMetadataProjection();
    IngestBlock beanBlock = blockMinting(100, 0xA1, 1, bean, 7, "Bean Token", "BEAN");
    IngestBlock burnedBlock = blockMinting(200, 0xA2, 2, burned, 5, "Burned Token", "BURN");
    IngestBlock burnBlock = blockMinting(300, 0xA3, 3, burned, -5, null, null);
    for (IngestBlock block : List.of(beanBlock, burnedBlock, burnBlock)) {
      index.apply(block);
      cip25.apply(block);
    }
    List<ProjectionRow> rows = new ArrayList<>();

    int emitted =
        CntAssetMetadataSnapshotProjection.emitFromQueryIndex(
            ProjectionContext.of("mainnet", index), cip25, new Cip26Registry(), rows::add);

    assertEquals(1, emitted);
    assertEquals(1, rows.size());
    assertEquals(ProjectionTableSpecs.CNT_ASSET_METADATA, rows.getFirst().table());
    String row = rows.getFirst().jsonLine();
    assertTrue(row.contains("\"source\":\"cip25\""), row);
    assertTrue(row.contains("\"name\":\"Bean Token\""), row);
    assertTrue(row.contains("\"ticker\":\"BEAN\""), row);
    assertTrue(row.contains("\"slot_no\":100"), row);
    assertTrue(row.contains("\"block_no\":1"), row);
    assertTrue(row.contains("\"tx_id\":\""), row);
    assertTrue(!row.contains("Burned Token"), row);
  }

  @Test
  void queryIndexSnapshotSkipsAssetsWithoutMetadata() {
    AssetId bean = Fixtures.asset(0x0A, "BEAN");
    InMemoryIndex index = new InMemoryIndex();
    index.apply(blockMinting(100, 0xA1, 1, bean, 7, null, null));
    List<ProjectionRow> rows = new ArrayList<>();

    int emitted =
        CntAssetMetadataSnapshotProjection.emitFromQueryIndex(
            ProjectionContext.of("mainnet", index), null, new Cip26Registry(), rows::add);

    assertEquals(0, emitted);
    assertTrue(rows.isEmpty());
  }

  @Test
  void offHeapSnapshotCanEmitCip26MetadataRowsWithoutCip25State(@TempDir Path dir)
      throws Exception {
    AssetId bean = Fixtures.asset(0x0A, "BEAN");
    Cip26Registry cip26 =
        new Cip26Registry()
            .register(
                new Cip26Entry(
                    Cip26Registry.subjectOf(KalxasFixtures.asset(bean)),
                    "Registry Bean",
                    "BEAN",
                    6,
                    "https://bean.example",
                    "registry description",
                    "iVBORw0"));
    List<ProjectionRow> rows = new ArrayList<>();

    try (OffHeapIndex index = oneAssetOffHeapIndex(dir.resolve("index"), bean)) {
      int emitted =
          CntAssetMetadataSnapshotProjection.emitFromOffHeap(
              "mainnet", index, null, cip26, rows::add);

      assertEquals(1, emitted);
      String row = rows.getFirst().jsonLine();
      assertTrue(row.contains("\"source\":\"cip26\""), row);
      assertTrue(row.contains("\"ticker\":\"BEAN\""), row);
      assertTrue(row.contains("\"decimals\":6"), row);
      assertTrue(row.contains("\"slot_no\":null"), row);
      assertTrue(row.contains("\"tx_id\":\"\""), row);
    }
  }

  private static IngestBlock blockMinting(
      long slot, int hash, long blockNo, AssetId asset, long quantity, String name, String ticker) {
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
                    Fixtures.oneAsset(asset, quantity)),
                Fixtures.emptyWits(),
                name == null ? null : aux721(asset, name, ticker),
                true)));
  }

  private static byte[] aux721(AssetId asset, String name, String ticker) {
    return new CborWriter()
        .writeTag(259)
        .writeMapHeader(1)
        .writeUInt(0)
        .writeMapHeader(1)
        .writeUInt(721)
        .writeMapHeader(1)
        .writeBytes(asset.policyId())
        .writeMapHeader(1)
        .writeBytes(asset.assetName())
        .writeMapHeader(3)
        .writeText("name")
        .writeText(name)
        .writeText("ticker")
        .writeText(ticker)
        .writeText("decimals")
        .writeUInt(6)
        .toByteArray();
  }

  private static OffHeapIndex oneAssetOffHeapIndex(Path indexDir, AssetId asset)
      throws IOException {
    OffHeapIndex index = new OffHeapIndex(indexDir, 4096, 10);
    index.apply(blockMinting(100, 0xA1, 1, asset, 7, null, null));
    index.compact();
    return index;
  }
}
