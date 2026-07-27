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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.index.AssetMetadataProjection.Cip25Record;
import com.zw3rk.bean.index.cnt.Cip26Registry;
import com.zw3rk.bean.index.projection.ProjectionContext;
import com.zw3rk.bean.index.projection.ProjectionRow;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The #96 byte-identical gate (PRD §8, Phase 4): the maintained RocksDB {@code ASSET_CIP25} CF must
 * serve CIP-25 records - and emit {@code cnt_asset_metadata} rows - byte-for-byte identical to the
 * {@link OnDiskCip25Records} fold oracle over a corpus of mints, re-mints, burns, v1 + v2 keys,
 * chunked image/description, {@code files}, and empty-vs-non-empty properties. The fold path stays
 * the permanent oracle/fallback (any drift fails this gate loudly), so the fold-free CF path can
 * never silently ship a divergence.
 */
final class Cip25CfVsFoldEquivalenceTest {

  private static final AssetId ALPHA = Fixtures.asset(0x0A, "ALPHA");
  private static final AssetId BETA = Fixtures.asset(0x0B, "BETA");
  private static final AssetId GAMMA = Fixtures.asset(0x0C, "GAMMA");
  private static final AssetId DELTA = Fixtures.asset(0x0D, "DELTA");
  private static final AssetId EPSILON = Fixtures.asset(0x0E, "EPS");
  private static final AssetId ZETA = Fixtures.asset(0x0F, "ZETA");

  private static final List<AssetId> ALL = List.of(ALPHA, BETA, GAMMA, DELTA, EPSILON, ZETA);

  /**
   * Mints, re-mints, burns, v1 + v2 keys, chunked strings, files, empty vs non-empty properties.
   */
  private static List<IngestBlock> corpus() {
    return List.of(
        // v2 ALPHA first mint (superseded), name/ticker/decimals.
        mint(
            100,
            0xA1,
            1,
            ALPHA,
            7,
            props("name", "Alpha v1", "ticker", "AAA", "decimals", dec(6)),
            false),
        // v2 BETA name + image only: non-empty properties with NONE of the resolver's read keys.
        mint(200, 0xA2, 2, BETA, 3, props("name", "Beta", "image", "ipfs://beta"), false),
        // v2 ALPHA re-mint: latest-mint-wins must overwrite block 1's snapshot.
        mint(
            300,
            0xA3,
            3,
            ALPHA,
            7,
            props("name", "Alpha v2", "ticker", "AAX", "decimals", dec(8)),
            false),
        // v2 GAMMA mint ...
        mint(400, 0xA4, 4, GAMMA, 5, props("name", "Gamma", "ticker", "GGG"), false),
        // ... then fully burned (supply 0): emit skips it, but the CF/spill still hold its
        // metadata.
        burn(500, 0xA5, 5, GAMMA, -5),
        // v2 DELTA: chunked image + chunked description, a files array, url + decimals.
        mint(
            600,
            0xA6,
            6,
            DELTA,
            2,
            props(
                "name",
                "Delta",
                "image",
                List.of("ipfs://part-one-", "part-two"),
                "description",
                List.of("a long ", "chunked ", "description"),
                "files",
                List.of(fileEntry("cover", "ipfs://cover")),
                "url",
                "https://delta.example",
                "decimals",
                dec(0)),
            false),
        // v1 EPSILON: hex-text policy/asset keys (Cip25.toBytes normalises to the minted bytes).
        mint(700, 0xA7, 7, EPSILON, 1, props("name", "Eps", "ticker", "EPS"), true),
        // v2 ZETA: an EMPTY 721 property map -> propertiesNonEmpty=false path.
        mint(800, 0xA8, 8, ZETA, 1, props(), false));
  }

  @Test
  void cfSourcedRecordsAndEmittedRowsEqualTheFold(@TempDir Path dir) throws Exception {
    Cip26Registry cip26 = new Cip26Registry();
    List<IngestBlock> corpus = corpus();

    Path store = dir.resolve("store");
    Path spillDir = dir.resolve("cip25-spill");
    try (RocksDbIndex rocks = RocksDbIndex.open(store)) {
      for (IngestBlock block : corpus) {
        rocks.applySettled(block);
      }
      rocks.finishSettledBackfill();
    }

    try (RocksDbReadView view = RocksDbReadView.openReadOnly(store);
        OnDiskCip25Records onDisk = OnDiskCip25Records.create(spillDir)) {
      for (IngestBlock block : corpus) {
        onDisk.apply(block);
      }
      onDisk.seal();

      // (1) Per-asset record equality: the CF and the fold return identical Cip25Records.
      for (AssetId asset : ALL) {
        var indexedAsset = KalxasFixtures.asset(asset);
        Optional<Cip25Record> cf = view.cip25Record(indexedAsset);
        Optional<Cip25Record> fold = onDisk.cip25Record(indexedAsset);
        assertEquals(fold.isPresent(), cf.isPresent(), "presence for " + hex(asset));
        if (fold.isPresent()) {
          assertEquals(
              fold.get().metadata().name(), cf.get().metadata().name(), "name " + hex(asset));
          assertEquals(fold.get().metadata().image(), cf.get().metadata().image(), "image");
          assertEquals(
              fold.get().metadata().mediaType(), cf.get().metadata().mediaType(), "mediaType");
          assertEquals(
              fold.get().metadata().description(),
              cf.get().metadata().description(),
              "description");
          assertEquals(
              fold.get().metadata().properties().get("ticker"),
              cf.get().metadata().properties().get("ticker"),
              "ticker");
          assertEquals(
              fold.get().metadata().properties().get("decimals"),
              cf.get().metadata().properties().get("decimals"),
              "decimals");
          assertEquals(
              fold.get().metadata().properties().get("url"),
              cf.get().metadata().properties().get("url"),
              "url");
          assertEquals(
              fold.get().metadata().properties().isEmpty(),
              cf.get().metadata().properties().isEmpty(),
              "properties.isEmpty");
          assertEquals(fold.get().slotNo(), cf.get().slotNo(), "slot");
          assertEquals(fold.get().blockNo(), cf.get().blockNo(), "block");
          assertArrayEquals(fold.get().txId(), cf.get().txId(), "txId");
        }
      }

      // (2) Emit equality: over the SAME QueryIndex (rocksView) the CF source and the fold source
      // yield byte-identical cnt_asset_metadata rows, in the same ascending asset-key order.
      List<ProjectionRow> cfRows = new ArrayList<>();
      List<ProjectionRow> foldRows = new ArrayList<>();
      CntAssetMetadataSnapshotProjection.emitFromQueryIndex(
          ProjectionContext.of("mainnet", view), view, cip26, cfRows::add);
      CntAssetMetadataSnapshotProjection.emitFromQueryIndex(
          ProjectionContext.of("mainnet", view), onDisk, cip26, foldRows::add);

      assertEquals(jsonLines(foldRows), jsonLines(cfRows), "cnt_asset_metadata rows identical");
      assertFalse(foldRows.isEmpty(), "corpus emits rows");
      // GAMMA was fully burned -> not emitted by either source.
      assertFalse(
          foldRows.stream().anyMatch(r -> r.jsonLine().contains("\"Gamma\"")),
          "burned asset skipped");
    }
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static List<String> jsonLines(List<ProjectionRow> rows) {
    return rows.stream().map(ProjectionRow::jsonLine).toList();
  }

  private static String hex(AssetId asset) {
    return java.util.HexFormat.of().formatHex(asset.policyId());
  }

  private static BigInteger dec(int d) {
    return BigInteger.valueOf(d);
  }

  private static Map<String, Object> props(Object... kv) {
    LinkedHashMap<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], kv[i + 1]);
    }
    return m;
  }

  private static Map<String, Object> fileEntry(String name, String src) {
    LinkedHashMap<String, Object> f = new LinkedHashMap<>();
    f.put("name", name);
    f.put("mediaType", "image/png");
    f.put("src", src);
    return f;
  }

  private static IngestBlock mint(
      long slot,
      int hash,
      long blockNo,
      AssetId asset,
      long quantity,
      Map<String, Object> props,
      boolean hexKeys) {
    MultiAsset one = Fixtures.oneAsset(asset, quantity);
    return new IngestBlock(
        Fixtures.point(slot, hash),
        blockNo,
        List.of(
            Fixtures.btx(
                Fixtures.txMint(
                    hash,
                    List.of(),
                    List.of(
                        Fixtures.assetOut(Fixtures.baseAddress(hash, hash + 1), 2_000_000L, one)),
                    one),
                Fixtures.emptyWits(),
                Fixtures.aux721(asset, props, hexKeys),
                true)));
  }

  private static IngestBlock burn(long slot, int hash, long blockNo, AssetId asset, long quantity) {
    return new IngestBlock(
        Fixtures.point(slot, hash),
        blockNo,
        List.of(
            Fixtures.btx(
                Fixtures.txMint(hash, List.of(), List.of(), Fixtures.oneAsset(asset, quantity)))));
  }
}
