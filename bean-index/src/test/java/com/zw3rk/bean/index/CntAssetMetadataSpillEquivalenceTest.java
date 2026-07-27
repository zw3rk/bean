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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.cnt.Cip26Entry;
import com.zw3rk.bean.index.cnt.Cip26Registry;
import com.zw3rk.bean.index.projection.ProjectionContext;
import com.zw3rk.bean.index.projection.ProjectionRow;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The on-disk CIP-25 spill ({@link OnDiskCip25Records}) must emit {@code cnt_asset_metadata} rows
 * byte-for-byte identical to the on-heap {@link AssetMetadataProjection}, in bounded heap. This is
 * the correctness gate for the streaming/spill export path (CntDexExportMain {@code
 * --token-metadata}): a from-genesis mainnet fold of ~10M assets could not hold the rich metadata
 * on-heap without a GC-death-spiral, so it spills — and the output may not change.
 */
final class CntAssetMetadataSpillEquivalenceTest {

  private static final AssetId ALPHA = Fixtures.asset(0x0A, "ALPHA");
  private static final AssetId BETA = Fixtures.asset(0x0B, "BETA");
  private static final AssetId GAMMA = Fixtures.asset(0x0C, "GAMMA");

  /** A representative corpus exercising latest-mint-wins, the sentinel path, and a burn. */
  private static List<IngestBlock> corpus() {
    return List.of(
        // Block 1: first ALPHA mint (later superseded) — name/ticker/decimals.
        mintBlock(
            100, 0xA1, 1, ALPHA, 7, props("name", "Alpha v1", "ticker", "AAA", "decimals", 6)),
        // Block 2: BETA — name + image only, no ticker/decimals/url: non-empty properties with none
        // of the resolver's read keys (the reconstruct-properties sentinel path).
        mintBlock(200, 0xA2, 2, BETA, 3, props("name", "Beta", "image", "ipfs://beta")),
        // Block 3: ALPHA re-mint — latest-mint-wins must overwrite block 1's snapshot.
        mintBlock(
            300, 0xA3, 3, ALPHA, 7, props("name", "Alpha v2", "ticker", "AAX", "decimals", 8)),
        // Block 4: GAMMA mint with metadata ...
        mintBlock(400, 0xA4, 4, GAMMA, 5, props("name", "Gamma", "ticker", "GGG")),
        // Block 5: ... then fully burned — supply 0, must be skipped by both paths.
        burnBlock(500, 0xA5, 5, GAMMA, -5));
  }

  @Test
  void spillEmitsIdenticalRowsToHeapProjection(@TempDir Path dir) throws Exception {
    Cip26Registry cip26 =
        new Cip26Registry()
            .register(
                new Cip26Entry(
                    Cip26Registry.subjectOf(KalxasFixtures.asset(BETA)),
                    "Registry Beta",
                    "BREG",
                    2,
                    "https://beta.example",
                    "beta registry description",
                    null));

    List<ProjectionRow> heapRows = new ArrayList<>();
    List<ProjectionRow> spillRows = new ArrayList<>();

    InMemoryIndex heapIndex = new InMemoryIndex();
    InMemoryIndex spillIndex = new InMemoryIndex();
    AssetMetadataProjection heap = new AssetMetadataProjection();
    Path workDir = dir.resolve("cip25-spill");
    try (OnDiskCip25Records spill = OnDiskCip25Records.create(workDir)) {
      for (IngestBlock block : corpus()) {
        heapIndex.apply(block);
        spillIndex.apply(block);
        heap.apply(block);
        spill.apply(block);
      }
      spill.seal();

      CntAssetMetadataSnapshotProjection.emitFromQueryIndex(
          ProjectionContext.of("mainnet", heapIndex), heap, cip26, heapRows::add);
      CntAssetMetadataSnapshotProjection.emitFromQueryIndex(
          ProjectionContext.of("mainnet", spillIndex), spill, cip26, spillRows::add);

      assertTrue(Files.exists(workDir), "spill work dir exists while open");
    }

    // Byte-for-byte identical output — same rows, keys, source tags, decimals + provenance.
    assertEquals(jsonLines(heapRows), jsonLines(spillRows));
    assertFalse(heapRows.isEmpty(), "corpus emits rows");
    assertFalse(Files.exists(workDir), "spill work dir removed on close");
  }

  @Test
  void spillHonoursLatestMintWinsAndSkipsBurnedAndSentinelProperties(@TempDir Path dir)
      throws Exception {
    InMemoryIndex index = new InMemoryIndex();
    List<ProjectionRow> rows = new ArrayList<>();
    Path workDir = dir.resolve("cip25-spill");
    try (OnDiskCip25Records spill = OnDiskCip25Records.create(workDir)) {
      for (IngestBlock block : corpus()) {
        index.apply(block);
        spill.apply(block);
      }
      spill.seal();
      CntAssetMetadataSnapshotProjection.emitFromQueryIndex(
          ProjectionContext.of("mainnet", index), spill, new Cip26Registry(), rows::add);
    }

    String alpha = rowFor(rows, ALPHA);
    // Latest mint (block 3) wins over block 1.
    assertTrue(alpha.contains("\"name\":\"Alpha v2\""), alpha);
    assertTrue(alpha.contains("\"ticker\":\"AAX\""), alpha);
    assertTrue(alpha.contains("\"decimals\":8"), alpha);
    assertFalse(alpha.contains("Alpha v1"), alpha);
    assertFalse(alpha.contains("\"AAA\""), alpha);
    assertTrue(alpha.contains("\"slot_no\":300"), alpha);
    assertTrue(alpha.contains("\"block_no\":3"), alpha);

    // BETA has non-empty properties (name/image) but none the resolver reads: source stays cip25
    // and the cip25 property-source provenance is preserved through the sentinel reconstruction.
    String beta = rowFor(rows, BETA);
    assertTrue(beta.contains("\"source\":\"cip25\""), beta);
    assertTrue(beta.contains("\"properties_sources\":\"cip25\""), beta);
    assertTrue(beta.contains("\"name\":\"Beta\""), beta);

    // GAMMA was fully burned (supply 0) — skipped.
    assertFalse(
        rows.stream().anyMatch(r -> r.jsonLine().contains("\"Gamma\"")), "burned asset skipped");
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static List<String> jsonLines(List<ProjectionRow> rows) {
    return rows.stream().map(ProjectionRow::jsonLine).toList();
  }

  private static String rowFor(List<ProjectionRow> rows, AssetId asset) {
    String policyHex = java.util.HexFormat.of().formatHex(asset.policyId());
    return rows.stream()
        .map(ProjectionRow::jsonLine)
        .filter(line -> line.contains("\"policy_id\":\"" + policyHex + "\""))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no row for asset " + policyHex));
  }

  private static Map<String, Object> props(Object... kv) {
    LinkedHashMap<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], kv[i + 1]);
    }
    return m;
  }

  private static IngestBlock mintBlock(
      long slot, int hash, long blockNo, AssetId asset, long quantity, Map<String, Object> props) {
    return new IngestBlock(
        Fixtures.point(slot, hash),
        blockNo,
        List.of(
            Fixtures.btx(
                Fixtures.txMint(
                    hash,
                    List.of(),
                    List.of(
                        Fixtures.assetOut(
                            Fixtures.baseAddress(hash, hash + 1),
                            2_000_000L,
                            Fixtures.oneAsset(asset, quantity))),
                    Fixtures.oneAsset(asset, quantity)),
                Fixtures.emptyWits(),
                aux721(asset, props),
                true)));
  }

  private static IngestBlock burnBlock(
      long slot, int hash, long blockNo, AssetId asset, long quantity) {
    return new IngestBlock(
        Fixtures.point(slot, hash),
        blockNo,
        List.of(
            Fixtures.btx(
                Fixtures.txMint(hash, List.of(), List.of(), Fixtures.oneAsset(asset, quantity)))));
  }

  private static byte[] aux721(AssetId asset, Map<String, Object> props) {
    CborWriter w =
        new CborWriter()
            .writeTag(259)
            .writeMapHeader(1)
            .writeUInt(0)
            .writeMapHeader(1)
            .writeUInt(721)
            .writeMapHeader(1)
            .writeBytes(asset.policyId())
            .writeMapHeader(1)
            .writeBytes(asset.assetName())
            .writeMapHeader(props.size());
    for (Map.Entry<String, Object> e : props.entrySet()) {
      w.writeText(e.getKey());
      switch (e.getValue()) {
        case String s -> w.writeText(s);
        case Integer i -> w.writeUInt(i);
        default -> throw new IllegalArgumentException("unsupported prop " + e.getValue());
      }
    }
    return w.toByteArray();
  }
}
