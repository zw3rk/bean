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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.InMemoryIndex.MetadataEntry;
import com.zw3rk.bean.index.analytics.JsonEachRowSinks;
import com.zw3rk.bean.index.cnt.Cip26Registry;
import com.zw3rk.bean.index.dex.DexOrderBookFill;
import com.zw3rk.bean.index.dex.DexRegistry;
import com.zw3rk.bean.index.dex.DexTransactionContextOrderBookFillDecoder;
import com.zw3rk.bean.index.dex.DexTransactionContextTradeDecoders;
import com.zw3rk.bean.index.dex.MuesliSwapAmm;
import com.zw3rk.bean.index.dex.MuesliSwapAmmFixtureSupport;
import com.zw3rk.bean.index.dex.SpectrumLegacyCfmmFixtureSupport;
import com.zw3rk.bean.index.dex.SundaeSwapV3;
import com.zw3rk.bean.index.dex.SundaeSwapV3FixtureSupport;
import com.zw3rk.bean.index.dex.WingRidersV2FixtureSupport;
import com.zw3rk.bean.index.projection.ProjectionSink;
import com.zw3rk.bean.index.projection.ProjectionTableSpecs;
import com.zw3rk.bean.index.projection.TableSpec;
import com.zw3rk.bean.kalxas.adapter.LedgerAddressAdapter;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Focused CNT/DEX exporter coverage for CIP-26 registry metadata behavior. */
final class CntDexExportMainTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] MIN_POOL_NFT_POLICY =
      HEX.parseHex("0be55d262b29f564998ff81efe21bdc0022621c12f15af08d0f2ddb1");
  private static final byte[] MIN_TOKEN_POLICY = minTokenPolicy();

  @Test
  void cip26DirPopulatesCntAssetRows(@TempDir Path dir) throws Exception {
    AssetId bean = KalxasFixtures.asset(0x0A, "BEAN");
    Path indexDir = dir.resolve("index");
    buildOneAssetIndex(indexDir, bean);

    Path cip26Dir = dir.resolve("cip26");
    Files.createDirectories(cip26Dir);
    Files.writeString(cip26Dir.resolve("bean.json"), cip26Mapping(bean), StandardCharsets.UTF_8);

    Path outDir = dir.resolve("out");
    String err =
        captureErr(
            () ->
                CntDexExportMain.main(
                    args(indexDir, outDir, dir.resolve("work"), "--cip26-dir=" + cip26Dir)));

    String row = Files.readString(outDir.resolve("cnt_asset.jsonl"), StandardCharsets.UTF_8);
    assertTrue(row.contains("\"ticker\":\"BEAN\""), row);
    assertTrue(row.contains("\"decimals\":6"), row);
    assertTrue(row.contains("\"name\":\"Bean Token\""), row);
    assertFalse(err.contains("without --cip26-dir"), err);
    assertCntOnlyOutput(outDir);
  }

  @Test
  void tokenMetadataFlagWritesExplicitMetadataRows(@TempDir Path dir) throws Exception {
    AssetId bean = KalxasFixtures.asset(0x0A, "BEAN");
    Path indexDir = dir.resolve("index");
    buildOneAssetIndex(indexDir, bean);

    Path cip26Dir = dir.resolve("cip26");
    Files.createDirectories(cip26Dir);
    Files.writeString(cip26Dir.resolve("bean.json"), cip26Mapping(bean), StandardCharsets.UTF_8);

    Path outDir = dir.resolve("out");
    CntDexExportMain.main(
        args(indexDir, outDir, dir.resolve("work"), "--cip26-dir=" + cip26Dir, "--token-metadata"));

    String row =
        Files.readString(outDir.resolve("cnt_asset_metadata.jsonl"), StandardCharsets.UTF_8);
    assertTrue(row.contains("\"source\":\"cip26\""), row);
    assertTrue(row.contains("\"ticker\":\"BEAN\""), row);
    assertTrue(row.contains("\"decimals\":6"), row);
    assertTrue(row.contains("\"tx_id\":\"\""), row);
  }

  @Test
  void missingCip26DirWarnsAndLeavesRegistryFieldsEmpty(@TempDir Path dir) throws Exception {
    AssetId bean = KalxasFixtures.asset(0x0A, "BEAN");
    Path indexDir = dir.resolve("index");
    buildOneAssetIndex(indexDir, bean);

    Path outDir = dir.resolve("out");
    String err =
        captureErr(() -> CntDexExportMain.main(args(indexDir, outDir, dir.resolve("work"))));

    String row = Files.readString(outDir.resolve("cnt_asset.jsonl"), StandardCharsets.UTF_8);
    assertTrue(err.contains("WARNING"), err);
    assertTrue(err.contains("without --cip26-dir"), err);
    assertTrue(err.contains("ticker/name fields are empty"), err);
    assertTrue(err.contains("decimals default to 0"), err);
    assertTrue(row.contains("\"ticker\":\"\""), row);
    assertTrue(row.contains("\"decimals\":0"), row);
    assertTrue(row.contains("\"name\":\"\""), row);
    assertCntOnlyOutput(outDir);
  }

  @Test
  void cntOnlyDoesNotEmitOrRewriteDexOutputs(@TempDir Path dir) throws Exception {
    AssetId bean = KalxasFixtures.asset(0x0A, "BEAN");
    Path indexDir = dir.resolve("index");
    buildOneAssetIndex(indexDir, bean);

    Path outDir = dir.resolve("out");
    Files.createDirectories(outDir);
    Path stalePoolState = outDir.resolve("dex_pool_state.jsonl");
    Path staleSwap = outDir.resolve("dex_swap.jsonl");
    Path staleOrderBookFill = outDir.resolve("dex_orderbook_fill.jsonl");
    Files.writeString(stalePoolState, "stale-pool-state\n", StandardCharsets.UTF_8);
    Files.writeString(staleSwap, "stale-swap\n", StandardCharsets.UTF_8);
    Files.writeString(staleOrderBookFill, "stale-order-book-fill\n", StandardCharsets.UTF_8);

    CntDexExportMain.main(args(indexDir, outDir, dir.resolve("work")));

    assertTrue(Files.exists(outDir.resolve("cnt_asset.jsonl")), "CNT output is still written");
    assertFalse(Files.exists(outDir.resolve("dex_pool_state.jsonl.tmp")), "pool tmp untouched");
    assertFalse(Files.exists(outDir.resolve("dex_swap.jsonl.tmp")), "swap tmp untouched");
    assertFalse(
        Files.exists(outDir.resolve("dex_orderbook_fill.jsonl.tmp")),
        "order-book fill tmp untouched");
    assertEquals(
        "stale-pool-state\n",
        Files.readString(stalePoolState, StandardCharsets.UTF_8),
        "cnt-only must not rewrite an existing pool-state export");
    assertEquals(
        "stale-swap\n",
        Files.readString(staleSwap, StandardCharsets.UTF_8),
        "cnt-only must not rewrite an existing swap export");
    assertEquals(
        "stale-order-book-fill\n",
        Files.readString(staleOrderBookFill, StandardCharsets.UTF_8),
        "cnt-only must not rewrite an existing order-book fill export");
  }

  @Test
  void cntOnlyRequiresOffHeapIndex(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet", "--cnt-only", "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(ex.getMessage().contains("--cnt-only requires --off-heap-index"), ex.getMessage());
  }

  @Test
  void rocksDbIndexSelectsRocksDbCntPath(@TempDir Path dir) throws Exception {
    AssetId bean = KalxasFixtures.asset(0x0A, "BEAN");
    Path indexDir = dir.resolve("rocks");
    buildOneAssetRocksIndex(indexDir, bean);

    Path cip26Dir = dir.resolve("cip26");
    Files.createDirectories(cip26Dir);
    Files.writeString(cip26Dir.resolve("bean.json"), cip26Mapping(bean), StandardCharsets.UTF_8);

    Path outDir = dir.resolve("out");
    CntDexExportMain.main(
        new String[] {
          "--network=mainnet",
          "--cnt-only",
          "--rocksdb-index=" + indexDir,
          "--rocksdb-read-mode=readonly",
          "--cip26-dir=" + cip26Dir,
          "--out-dir=" + outDir
        });

    String row = Files.readString(outDir.resolve("cnt_asset.jsonl"), StandardCharsets.UTF_8);
    assertTrue(row.contains("\"ticker\":\"BEAN\""), row);
    // Read straight from the maintained ASSET_HOLDER_COUNT projection: BEAN sits in one output.
    assertTrue(row.contains("\"holder_count\":1"), row);
    assertCntOnlyOutput(outDir);
  }

  @Test
  void rocksDbAndOffHeapIndexAreMutuallyExclusive(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--cnt-only",
                      "--rocksdb-index=" + dir.resolve("rocks"),
                      "--off-heap-index=" + dir.resolve("lsm"),
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(ex.getMessage().contains("only one of --rocksdb-index"), ex.getMessage());
  }

  @Test
  void checkpointModeReadsAFrozenSnapshotDir(@TempDir Path dir) throws Exception {
    AssetId bean = KalxasFixtures.asset(0x0A, "BEAN");
    Path checkpointDir = dir.resolve("frozen");
    buildOneAssetRocksCheckpoint(dir.resolve("rocks"), checkpointDir, bean);

    Path cip26Dir = dir.resolve("cip26");
    Files.createDirectories(cip26Dir);
    Files.writeString(cip26Dir.resolve("bean.json"), cip26Mapping(bean), StandardCharsets.UTF_8);

    Path outDir = dir.resolve("out");
    CntDexExportMain.main(
        new String[] {
          "--network=mainnet",
          "--cnt-only",
          "--rocksdb-read-mode=checkpoint",
          "--rocksdb-checkpoint-dir=" + checkpointDir,
          "--cip26-dir=" + cip26Dir,
          "--out-dir=" + outDir
        });

    String row = Files.readString(outDir.resolve("cnt_asset.jsonl"), StandardCharsets.UTF_8);
    assertTrue(row.contains("\"ticker\":\"BEAN\""), row);
    assertTrue(row.contains("\"holder_count\":1"), row);
    assertCntOnlyOutput(outDir);
  }

  @Test
  void checkpointModeRequiresCheckpointDir(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--cnt-only",
                      "--rocksdb-read-mode=checkpoint",
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(ex.getMessage().contains("requires --rocksdb-checkpoint-dir"), ex.getMessage());
  }

  @Test
  void checkpointDirRequiresCheckpointMode(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--cnt-only",
                      "--rocksdb-checkpoint-dir=" + dir.resolve("frozen"),
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(
        ex.getMessage().contains("requires --rocksdb-read-mode=checkpoint"), ex.getMessage());
  }

  @Test
  void checkpointModeRejectsAlsoPassingRocksdbIndex(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--cnt-only",
                      "--rocksdb-read-mode=checkpoint",
                      "--rocksdb-checkpoint-dir=" + dir.resolve("frozen"),
                      "--rocksdb-index=" + dir.resolve("rocks"),
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(ex.getMessage().contains("do not also pass"), ex.getMessage());
  }

  @Test
  void rocksDbReadModeRejectsUnknownValue(@TempDir Path dir) throws Exception {
    AssetId bean = KalxasFixtures.asset(0x0A, "BEAN");
    Path indexDir = dir.resolve("rocks");
    buildOneAssetRocksIndex(indexDir, bean);
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--cnt-only",
                      "--rocksdb-index=" + indexDir,
                      "--rocksdb-read-mode=bogus",
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(ex.getMessage().contains("--rocksdb-read-mode must be"), ex.getMessage());
  }

  @Test
  void clickHouseAppendRequiresExplicitReplayAcknowledgement(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--cnt-only",
                      "--off-heap-index=" + dir.resolve("index"),
                      "--clickhouse=http://127.0.0.1:8123"
                    }));

    assertTrue(ex.getMessage().contains("--clickhouse-append"), ex.getMessage());
  }

  @Test
  void dexOnlyRequiresExplicitDex(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--dex-only",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(ex.getMessage().contains("--dex-only requires --dex=<DEX>"), ex.getMessage());
  }

  @Test
  void tokenMetadataRequiresCntOutput(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--dex-only",
                      "--dex=MINSWAP_V1",
                      "--token-metadata",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(ex.getMessage().contains("--token-metadata requires CNT output"), ex.getMessage());
  }

  @Test
  void dexFilterRequiresDexOnly(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--dex=MINSWAP_V1",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(ex.getMessage().contains("--dex=<DEX> requires --dex-only"), ex.getMessage());
  }

  @Test
  void cntOnlyAndDexOnlyAreMutuallyExclusive(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--cnt-only",
                      "--dex-only",
                      "--dex=MINSWAP_V1",
                      "--off-heap-index=" + dir.resolve("index"),
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(ex.getMessage().contains("mutually exclusive"), ex.getMessage());
  }

  @Test
  void sundaeDexOnlyRequiresContextTradeFlag(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--dex-only",
                      "--dex=SUNDAESWAP_V3",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(
        ex.getMessage().contains("--experimental-sundae-v3-context-trades"), ex.getMessage());
  }

  @Test
  void wingRidersDexOnlyDoesNotRequireSundaeContextTradeFlag(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--dex-only",
                      "--dex=WINGRIDERS_V2",
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(ex.getMessage().contains("missing --immutabledb"), ex.getMessage());
    assertFalse(
        ex.getMessage().contains("--experimental-sundae-v3-context-trades"), ex.getMessage());
  }

  @Test
  void wingRidersDexOnlyRequiresOffHeapIndexForDatumHashPools(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--dex-only",
                      "--dex=WINGRIDERS_V2",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(
        ex.getMessage().contains("--dex=WINGRIDERS_V2 requires --off-heap-index"), ex.getMessage());
    assertFalse(
        ex.getMessage().contains("--experimental-sundae-v3-context-trades"), ex.getMessage());
  }

  @Test
  void dexOnlyRejectsUnwiredEnumFilters(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--dex-only",
                      "--dex=GENIUSYIELD",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(ex.getMessage().contains("--dex=GENIUSYIELD is not wired"), ex.getMessage());
    assertTrue(ex.getMessage().contains("MINSWAP_V1"), ex.getMessage());
    assertTrue(ex.getMessage().contains("WINGRIDERS_V2"), ex.getMessage());
  }

  @Test
  void dexOnlyRejectsFiltersWhenNetworkRegistryIsEmpty(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=preview",
                      "--dex-only",
                      "--dex=MINSWAP_V1",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(
        ex.getMessage()
            .contains("--dex=MINSWAP_V1 is not wired for cntDexExport on network preview"),
        ex.getMessage());
  }

  @Test
  void sundaeFastBackfillRequiresSundaeDexOnly(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--sundae-v3-fast-backfill",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out"),
                      "--experimental-sundae-v3-context-trades"
                    }));
    assertTrue(
        ex.getMessage()
            .contains("--sundae-v3-fast-backfill requires --dex-only --dex=SUNDAESWAP_V3"),
        ex.getMessage());
  }

  @Test
  void sundaeFastBackfillRequiresACandidateIndex(@TempDir Path dir) {
    // With neither --off-heap-index (LSM) nor --rocksdb-index (secondary) the fast backfill has no
    // pre-built candidate index to narrow the pool scan, so it fails fast pointing at both options.
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--dex-only",
                      "--dex=SUNDAESWAP_V3",
                      "--sundae-v3-fast-backfill",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out"),
                      "--experimental-sundae-v3-context-trades"
                    }));
    assertTrue(
        ex.getMessage().contains("--sundae-v3-fast-backfill requires a pre-built candidate index"),
        ex.getMessage());
    assertTrue(ex.getMessage().contains("--rocksdb-index"), ex.getMessage());
    assertTrue(ex.getMessage().contains("--off-heap-index"), ex.getMessage());
  }

  @Test
  void unknownDexFilterIsRejected(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--dex-only",
                      "--dex=NOT_A_DEX",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out")
                    }));
    assertTrue(ex.getMessage().contains("unknown --dex=NOT_A_DEX"), ex.getMessage());
  }

  @Test
  void blockRangeRequiresDexOnly(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    args(
                        dir.resolve("index"),
                        dir.resolve("out"),
                        dir.resolve("work"),
                        "--from-block-no=10",
                        "--to-block-no=20")));
    assertTrue(ex.getMessage().contains("require --dex-only --dex=<DEX>"), ex.getMessage());
  }

  @Test
  void blockRangeRejectsCntOutputPathEvenWithDiagnosticOptIn(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out"),
                      "--from-block-no=10",
                      "--to-block-no=20",
                      "--range-diagnostic"
                    }));
    assertTrue(ex.getMessage().contains("ranged CNT output is not supported"), ex.getMessage());
  }

  @Test
  void blockRangeRequiresDiagnosticOptIn(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--dex-only",
                      "--dex=MINSWAP_V1",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out"),
                      "--from-block-no=10",
                      "--to-block-no=20"
                    }));
    assertTrue(ex.getMessage().contains("--range-diagnostic"), ex.getMessage());
  }

  @Test
  void diagnosticBlockRangeReportsIncompleteAndDoesNotEmitCntRows(@TempDir Path dir)
      throws Exception {
    Path immutable = dir.resolve("immutable");
    try (ImmutableDb ignored = new ImmutableDb(immutable)) {
      // Empty test store; this exercises CLI/report semantics without pretending the range is
      // complete.
    }

    Path out = dir.resolve("out");
    CntDexExportMain.main(
        new String[] {
          "--network=mainnet",
          "--dex-only",
          "--dex=MINSWAP_V1",
          "--immutabledb=" + immutable,
          "--out-dir=" + out,
          "--from-block-no=10",
          "--to-block-no=20",
          "--range-diagnostic"
        });

    String summary =
        Files.readString(
            out.resolve(CntDexExportMain.RANGE_DIAGNOSTIC_SUMMARY), StandardCharsets.UTF_8);
    assertTrue(summary.contains("range_complete=false"), summary);
    assertTrue(summary.contains("range_mode=diagnostic_unseeded"), summary);
    assertTrue(summary.contains("production_load_evidence=false"), summary);
    assertTrue(summary.contains("cnt_rows_allowed=false"), summary);
    assertTrue(summary.contains("dex=MINSWAP_V1"), summary);
    assertTrue(summary.contains("from_block_no=10"), summary);
    assertTrue(summary.contains("to_block_no=20"), summary);
    assertFalse(
        Files.exists(out.resolve("cnt_asset.jsonl")), "ranged diagnostic must not emit CNT");
  }

  @Test
  void blockRangeRejectsInvertedBounds(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--dex-only",
                      "--dex=MINSWAP_V1",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out"),
                      "--from-block-no=20",
                      "--to-block-no=10"
                    }));
    assertTrue(ex.getMessage().contains("must be <= --to-block-no"), ex.getMessage());
  }

  @Test
  void blockRangeRejectsNonNumericBounds(@TempDir Path dir) {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                CntDexExportMain.main(
                    new String[] {
                      "--network=mainnet",
                      "--dex-only",
                      "--dex=MINSWAP_V1",
                      "--immutabledb=" + dir.resolve("immutable"),
                      "--out-dir=" + dir.resolve("out"),
                      "--from-block-no=not-a-number"
                    }));
    assertTrue(ex.getMessage().contains("--from-block-no must be an integer"), ex.getMessage());
  }

  @Test
  void dexExportHelperWritesSundaeContextSwapRows(@TempDir Path dir) throws Exception {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    Path outDir = dir.resolve("dex-out");

    long applied;
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
      applied =
          CntDexExportMain.exportDexRows(
              "mainnet",
              List.of(c.block()),
              c.index(),
              DexTransactionContextTradeDecoders.sundaeSwapV3(),
              sink);
    }

    assertEquals(1, applied);
    String pool = Files.readString(outDir.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
    assertTrue(pool.contains("\"dex\":\"SUNDAESWAP_V3\""), pool);
    String swap = Files.readString(outDir.resolve("dex_swap.jsonl"), StandardCharsets.UTF_8);
    assertTrue(swap.contains("\"dex\":\"SUNDAESWAP_V3\""), swap);
    assertTrue(swap.contains("\"ada_volume\":0"), swap);
    assertTrue(swap.contains("\"tx_id\":\"" + c.scoop().txId() + "\""), swap);
    assertTrue(swap.contains("\"slot_no\":" + c.scoop().slot()), swap);
    assertTrue(swap.contains("\"block_no\":" + c.scoop().blockNo()), swap);
    assertTrue(
        swap.contains(
            "\"order_ref\":\"" + c.order().ref().txIdHex() + "#" + c.order().ref().index() + "\""),
        swap);
    assertTrue(swap.contains("\"order_gross_input\":" + c.order().offerAmount()), swap);
    assertTrue(
        swap.contains("\"order_gross_output\":" + c.scoop().expectedDeltaB().negate()), swap);
    assertTrue(swap.contains("\"order_min_output\":" + c.order().minimumReceiveAmount()), swap);
    assertTrue(swap.contains("\"order_payout\":" + c.scoop().expectedDeltaB().negate()), swap);
    assertTrue(swap.contains("\"order_fee_side\":\"symmetric\""), swap);
  }

  @Test
  void dexExportHelperCanRouteRowsThroughProjectionSink() {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    List<TableSpec> tables = new ArrayList<>();
    ProjectionSink sink =
        row -> {
          tables.add(row.table());
          assertTrue(row.jsonLine().contains("\"network\":\"mainnet\""), row.jsonLine());
        };

    long applied =
        CntDexExportMain.exportDexRows(
            "mainnet",
            List.of(c.block()),
            c.index(),
            DexTransactionContextTradeDecoders.sundaeSwapV3(),
            sink);

    assertEquals(1, applied);
    assertTrue(tables.contains(ProjectionTableSpecs.DEX_POOL_STATE), tables.toString());
    assertTrue(tables.contains(ProjectionTableSpecs.DEX_SWAP), tables.toString());
    assertFalse(tables.contains(ProjectionTableSpecs.CNT_ASSET), tables.toString());
  }

  @Test
  void dexExportHelperWritesWingRidersRowsWithDexFilter(@TempDir Path dir) throws Exception {
    WingRidersV2FixtureSupport.Case c = WingRidersV2FixtureSupport.adaWrt();
    Path outDir = dir.resolve("wingriders-out");

    long applied;
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
      applied =
          CntDexExportMain.exportDexRows(
              "mainnet",
              List.of(c.beforeBlock(), c.afterBlock()),
              new InMemoryIndex(),
              DexTransactionContextTradeDecoders.none(),
              sink,
              Optional.of(Dex.WINGRIDERS_V2));
    }

    assertEquals(2, applied);
    String pool = Files.readString(outDir.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
    assertTrue(pool.contains("\"dex\":\"WINGRIDERS_V2\""), pool);
    assertTrue(pool.contains("\"reserve_a\":" + c.after().expectedReserveA()), pool);
    assertTrue(pool.contains("\"reserve_b\":" + c.after().expectedReserveB()), pool);
    assertTrue(pool.contains("\"fee_numerator\":35"), pool);
    assertFalse(pool.contains("\"dex\":\"MINSWAP_V1\""), pool);

    String swap = Files.readString(outDir.resolve("dex_swap.jsonl"), StandardCharsets.UTF_8);
    assertTrue(swap.contains("\"dex\":\"WINGRIDERS_V2\""), swap);
    assertTrue(swap.contains("\"amount_in\":" + c.scoop().expectedDeltaReserveB()), swap);
    assertTrue(swap.contains("\"amount_out\":" + c.scoop().expectedDeltaReserveA().negate()), swap);
    assertTrue(swap.contains("\"order_ref\":\"\""), swap);
    assertFalse(
        Files.exists(outDir.resolve("dex_orderbook_fill.jsonl")),
        "AMM reserve-delta export must not write order-book fills");

    WingRidersV2FixtureSupport.Case adaToWrt = WingRidersV2FixtureSupport.adaWrtAdaToWrt();
    Path adaToWrtOut = dir.resolve("wingriders-ada-to-wrt-out");
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(adaToWrtOut)) {
      applied =
          CntDexExportMain.exportDexRows(
              "mainnet",
              List.of(adaToWrt.beforeBlock(), adaToWrt.afterBlock()),
              new InMemoryIndex(),
              DexTransactionContextTradeDecoders.none(),
              sink,
              Optional.of(Dex.WINGRIDERS_V2));
    }
    assertEquals(2, applied);
    String adaToWrtSwap =
        Files.readString(adaToWrtOut.resolve("dex_swap.jsonl"), StandardCharsets.UTF_8);
    assertTrue(adaToWrtSwap.contains("\"dex\":\"WINGRIDERS_V2\""), adaToWrtSwap);
    assertTrue(adaToWrtSwap.contains("\"asset_in\":\"lovelace\""), adaToWrtSwap);
    assertTrue(
        adaToWrtSwap.contains("\"amount_in\":" + adaToWrt.scoop().expectedDeltaReserveA()),
        adaToWrtSwap);
    assertTrue(
        adaToWrtSwap.contains(
            "\"amount_out\":" + adaToWrt.scoop().expectedDeltaReserveB().negate()),
        adaToWrtSwap);
    assertTrue(
        adaToWrtSwap.contains("\"ada_volume\":" + adaToWrt.scoop().expectedDeltaReserveA()),
        adaToWrtSwap);
    assertTrue(adaToWrtSwap.contains("\"order_ref\":\"\""), adaToWrtSwap);
    assertFalse(
        Files.exists(adaToWrtOut.resolve("dex_orderbook_fill.jsonl")),
        "AMM reserve-delta export must not write order-book fills");

    Path filteredOut = dir.resolve("wingriders-filtered-out");
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(filteredOut)) {
      CntDexExportMain.exportDexRows(
          "mainnet",
          List.of(c.beforeBlock(), c.afterBlock()),
          new InMemoryIndex(),
          DexTransactionContextTradeDecoders.none(),
          sink,
          Optional.of(Dex.MINSWAP_V1));
    }
    assertFalse(
        Files.exists(filteredOut.resolve("dex_pool_state.jsonl")),
        "Minswap-only export filter must exclude WingRiders pool rows");
    assertFalse(
        Files.exists(filteredOut.resolve("dex_swap.jsonl")),
        "Minswap-only export filter must exclude WingRiders swap rows");
  }

  @Test
  void dexExportHelperKeepsWingRidersLiquidityMovementsOutOfSwapRows(@TempDir Path dir)
      throws Exception {
    WingRidersV2FixtureSupport.Case addLiquidity = WingRidersV2FixtureSupport.adaWrtAddLiquidity();
    WingRidersV2FixtureSupport.Case withdrawLiquidity =
        WingRidersV2FixtureSupport.adaWrtWithdrawLiquidity();
    Path outDir = dir.resolve("wingriders-non-swap-out");

    long applied;
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
      applied =
          CntDexExportMain.exportDexRows(
              "mainnet",
              List.of(
                  addLiquidity.beforeBlock(),
                  addLiquidity.afterBlock(),
                  withdrawLiquidity.beforeBlock(),
                  withdrawLiquidity.afterBlock()),
              new InMemoryIndex(),
              DexTransactionContextTradeDecoders.none(),
              sink,
              Optional.of(Dex.WINGRIDERS_V2));
    }

    assertEquals(4, applied);
    String pool = Files.readString(outDir.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
    assertTrue(pool.contains("\"dex\":\"WINGRIDERS_V2\""), pool);
    assertTrue(
        pool.contains(
            "\"pool_id\":\"" + HEX.formatHex(addLiquidity.after().lpToken().assetName()) + "\""),
        pool);
    assertTrue(
        pool.contains(
            "\"pool_id\":\""
                + HEX.formatHex(withdrawLiquidity.after().lpToken().assetName())
                + "\""),
        pool);
    assertFalse(
        Files.exists(outDir.resolve("dex_swap.jsonl")),
        "WingRiders add/withdraw liquidity movements must not export swap rows");
    assertFalse(
        Files.exists(outDir.resolve("dex_orderbook_fill.jsonl")),
        "WingRiders AMM liquidity movement export must not write order-book fills");
  }

  @Test
  void dexExportHelperKeepsWingRidersTreasuryMovementsOutOfSwapRows(@TempDir Path dir)
      throws Exception {
    for (WingRidersV2FixtureSupport.Case c :
        List.of(
            WingRidersV2FixtureSupport.adaWrtTreasuryExtraction(),
            WingRidersV2FixtureSupport.adaWrtTreasuryRewardAccrual())) {
      Path outDir = dir.resolve("wingriders-treasury-" + c.scoop().txId());
      IngestBlock beforeBlock = c.beforeBlock();
      IngestBlock afterBlock = c.afterBlock();
      String beforeTxId = HEX.formatHex(beforeBlock.transactions().getFirst().transaction().txId());
      String afterTxId = HEX.formatHex(afterBlock.transactions().getFirst().transaction().txId());

      long applied;
      try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
        applied =
            CntDexExportMain.exportDexRows(
                "mainnet",
                List.of(beforeBlock, afterBlock),
                new InMemoryIndex(),
                DexTransactionContextTradeDecoders.none(),
                sink,
                Optional.of(Dex.WINGRIDERS_V2));
      }

      assertEquals(2, applied, c.scoop().txId());
      String pool =
          Files.readString(outDir.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
      assertEquals(2, pool.lines().count(), pool);
      assertTrue(pool.contains("\"dex\":\"WINGRIDERS_V2\""), pool);
      assertTrue(
          pool.contains("\"pool_id\":\"" + HEX.formatHex(c.after().lpToken().assetName()) + "\""),
          pool);
      assertTrue(pool.contains("\"tx_id\":\"" + beforeTxId + "\""), pool);
      assertTrue(pool.contains("\"tx_id\":\"" + afterTxId + "\""), pool);
      assertTrue(pool.contains("\"reserve_a\":" + c.before().expectedReserveA()), pool);
      assertTrue(pool.contains("\"reserve_b\":" + c.before().expectedReserveB()), pool);
      assertTrue(pool.contains("\"reserve_a\":" + c.after().expectedReserveA()), pool);
      assertTrue(pool.contains("\"reserve_b\":" + c.after().expectedReserveB()), pool);
      assertFalse(
          Files.exists(outDir.resolve("dex_swap.jsonl")),
          "WingRiders treasury-only movements must not export swap rows");
      assertFalse(
          Files.exists(outDir.resolve("dex_orderbook_fill.jsonl")),
          "WingRiders AMM treasury movement export must not write order-book fills");
    }
  }

  @Test
  void dexExportHelperWritesSpectrumLegacyCfmmRowsWithExplicitLocalRegistry(@TempDir Path dir)
      throws Exception {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture c =
        SpectrumLegacyCfmmFixtureSupport.legacyCfmmV1();
    IngestBlock block = c.block(0x76, 0x76);
    Path outDir = dir.resolve("spectrum-out");

    long applied;
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
      applied =
          CntDexExportMain.exportDexRows(
              "mainnet",
              List.of(block),
              new InMemoryIndex(),
              SpectrumLegacyCfmmFixtureSupport.localRegistry(),
              DexTransactionContextTradeDecoders.none(),
              List.of(),
              sink,
              Optional.of(Dex.SPECTRUM_LEGACY_CFMM));
    }

    assertEquals(1, applied);
    String pool = Files.readString(outDir.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
    assertTrue(pool.contains("\"dex\":\"SPECTRUM_LEGACY_CFMM\""), pool);
    assertTrue(pool.contains("\"pool_id\":\"" + c.poolId() + "\""), pool);
    assertTrue(pool.contains("\"asset_a\":\"lovelace\""), pool);
    assertTrue(pool.contains("\"reserve_a\":" + c.coin()), pool);
    assertTrue(pool.contains("\"reserve_b\":" + c.assetYQuantity()), pool);
    assertTrue(pool.contains("\"fee_numerator\":3"), pool);
    assertTrue(pool.contains("\"fee_denominator\":1000"), pool);
    assertTrue(
        pool.contains(
            "\"tx_id\":\""
                + HEX.formatHex(block.transactions().getFirst().transaction().txId())
                + "\""),
        pool);
    assertTrue(pool.contains("\"block_no\":" + c.blockNo()), pool);
    assertFalse(
        Files.exists(outDir.resolve("dex_swap.jsonl")),
        "one Spectrum legacy pool sighting must not export swap rows");
    assertFalse(
        Files.exists(outDir.resolve("dex_orderbook_fill.jsonl")),
        "AMM pool export must not write order-book fills");

    Path defaultRegistryOut = dir.resolve("spectrum-default-registry-out");
    try (JsonEachRowSinks.DirectorySink sink =
        new JsonEachRowSinks.DirectorySink(defaultRegistryOut)) {
      CntDexExportMain.exportDexRows(
          "mainnet",
          List.of(c.block(0x77, 0x77)),
          new InMemoryIndex(),
          DexTransactionContextTradeDecoders.none(),
          sink,
          Optional.of(Dex.SPECTRUM_LEGACY_CFMM));
    }
    assertFalse(
        Files.exists(defaultRegistryOut.resolve("dex_pool_state.jsonl")),
        "default mainnet registry must not export Spectrum legacy pools");
    assertFalse(
        Files.exists(defaultRegistryOut.resolve("dex_swap.jsonl")),
        "default mainnet registry must not export Spectrum legacy swaps");
    assertFalse(
        Files.exists(defaultRegistryOut.resolve("dex_orderbook_fill.jsonl")),
        "default mainnet registry must not export Spectrum legacy order-book fills");
  }

  @Test
  void dexExportHelperWritesSplashCurrentCfmmRowsWithExplicitLocalRegistry(@TempDir Path dir)
      throws Exception {
    for (SpectrumLegacyCfmmFixtureSupport.PoolFixture c :
        List.of(
            SpectrumLegacyCfmmFixtureSupport.cfmmV5(), SpectrumLegacyCfmmFixtureSupport.cfmmV6())) {
      SpectrumLegacyCfmmFixtureSupport.PoolFixture changed =
          c.withBalances(c.coin() + 10_000_000L, c.assetYQuantity().subtract(BigInteger.TEN));
      Path outDir =
          dir.resolve("splash-current-out-" + c.surface().replaceAll("[^A-Za-z0-9_-]", "_"));

      long applied;
      try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
        applied =
            CntDexExportMain.exportDexRows(
                "mainnet",
                List.of(c.block(0x78, 0x78), changed.block(0x79, 0x79)),
                new InMemoryIndex(),
                SpectrumLegacyCfmmFixtureSupport.splashCurrentLocalRegistry(),
                DexTransactionContextTradeDecoders.none(),
                List.of(),
                sink,
                Optional.of(Dex.SPLASH_CURRENT_CFMM));
      }

      assertEquals(2, applied, c.surface());
      String pool =
          Files.readString(outDir.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
      assertEquals(2, pool.lines().count(), pool);
      assertTrue(pool.contains("\"dex\":\"SPLASH_CURRENT_CFMM\""), pool);
      assertTrue(pool.contains("\"pool_id\":\"" + c.poolId() + "\""), pool);
      assertTrue(pool.contains("\"asset_a\":\"lovelace\""), pool);
      assertTrue(pool.contains("\"reserve_a\":" + c.coin()), pool);
      assertTrue(pool.contains("\"reserve_a\":" + changed.coin()), pool);
      assertTrue(pool.contains("\"reserve_b\":" + c.assetYQuantity()), pool);
      assertTrue(pool.contains("\"reserve_b\":" + changed.assetYQuantity()), pool);
      assertTrue(pool.contains("\"fee_numerator\":" + (100_000 - c.apiPoolFeeNumX())), pool);
      assertTrue(pool.contains("\"fee_denominator\":100000"), pool);
      assertFalse(
          Files.exists(outDir.resolve("dex_swap.jsonl")),
          "Splash current CFMM rows must not export reserve-delta swaps without a context decoder");
      assertFalse(
          Files.exists(outDir.resolve("dex_orderbook_fill.jsonl")),
          "AMM pool export must not write order-book fills");

      Path defaultRegistryOut =
          dir.resolve(
              "splash-current-default-registry-out-"
                  + c.surface().replaceAll("[^A-Za-z0-9_-]", "_"));
      try (JsonEachRowSinks.DirectorySink sink =
          new JsonEachRowSinks.DirectorySink(defaultRegistryOut)) {
        CntDexExportMain.exportDexRows(
            "mainnet",
            List.of(c.block(0x7A, 0x7A)),
            new InMemoryIndex(),
            DexTransactionContextTradeDecoders.none(),
            sink,
            Optional.of(Dex.SPLASH_CURRENT_CFMM));
      }
      assertFalse(
          Files.exists(defaultRegistryOut.resolve("dex_pool_state.jsonl")),
          "default mainnet registry must not export Splash current CFMM pools");
      assertFalse(
          Files.exists(defaultRegistryOut.resolve("dex_swap.jsonl")),
          "default mainnet registry must not export Splash current CFMM swaps");
      assertFalse(
          Files.exists(defaultRegistryOut.resolve("dex_orderbook_fill.jsonl")),
          "default mainnet registry must not export Splash current CFMM order-book fills");
    }
  }

  @Test
  void dexExportHelperWritesSplashWeightedRowsWithExplicitLocalRegistry(@TempDir Path dir)
      throws Exception {
    SpectrumLegacyCfmmFixtureSupport.PoolFixture c = SpectrumLegacyCfmmFixtureSupport.weightedV2();
    SpectrumLegacyCfmmFixtureSupport.PoolFixture changed =
        c.withBalances(c.coin() + 10_000_000L, c.assetYQuantity().subtract(BigInteger.TEN));
    Path outDir = dir.resolve("splash-weighted-out");

    long applied;
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
      applied =
          CntDexExportMain.exportDexRows(
              "mainnet",
              List.of(c.block(0x7F, 0x7F), changed.block(0x80, 0x80)),
              new InMemoryIndex(),
              SpectrumLegacyCfmmFixtureSupport.splashWeightedLocalRegistry(),
              DexTransactionContextTradeDecoders.none(),
              List.of(),
              sink,
              Optional.of(Dex.SPLASH_WEIGHTED_V2));
    }

    assertEquals(2, applied);
    String pool = Files.readString(outDir.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
    assertEquals(2, pool.lines().count(), pool);
    assertTrue(pool.contains("\"dex\":\"SPLASH_WEIGHTED_V2\""), pool);
    assertTrue(pool.contains("\"pool_id\":\"" + c.poolId() + "\""), pool);
    assertTrue(pool.contains("\"asset_a\":\"lovelace\""), pool);
    assertTrue(pool.contains("\"reserve_a\":" + c.coin()), pool);
    assertTrue(pool.contains("\"reserve_a\":" + changed.coin()), pool);
    assertTrue(pool.contains("\"reserve_b\":" + c.assetYQuantity()), pool);
    assertTrue(pool.contains("\"reserve_b\":" + changed.assetYQuantity()), pool);
    assertTrue(pool.contains("\"fee_numerator\":" + (100_000 - c.apiPoolFeeNumX())), pool);
    assertTrue(pool.contains("\"fee_denominator\":100000"), pool);
    assertFalse(
        Files.exists(outDir.resolve("dex_swap.jsonl")),
        "Splash weighted rows must not export reserve-delta swaps without a context decoder");
    assertFalse(
        Files.exists(outDir.resolve("dex_orderbook_fill.jsonl")),
        "AMM pool export must not write order-book fills");

    Path defaultRegistryOut = dir.resolve("splash-weighted-default-registry-out");
    try (JsonEachRowSinks.DirectorySink sink =
        new JsonEachRowSinks.DirectorySink(defaultRegistryOut)) {
      CntDexExportMain.exportDexRows(
          "mainnet",
          List.of(c.block(0x81, 0x81)),
          new InMemoryIndex(),
          DexTransactionContextTradeDecoders.none(),
          sink,
          Optional.of(Dex.SPLASH_WEIGHTED_V2));
    }
    assertFalse(
        Files.exists(defaultRegistryOut.resolve("dex_pool_state.jsonl")),
        "default mainnet registry must not export Splash weighted pools");
    assertFalse(
        Files.exists(defaultRegistryOut.resolve("dex_swap.jsonl")),
        "default mainnet registry must not export Splash weighted swaps");
    assertFalse(
        Files.exists(defaultRegistryOut.resolve("dex_orderbook_fill.jsonl")),
        "default mainnet registry must not export Splash weighted order-book fills");
  }

  @Test
  void dexExportHelperWritesMuesliAmmRowsWithExplicitLocalRegistry(@TempDir Path dir)
      throws Exception {
    MuesliSwapAmmFixtureSupport.Case c = MuesliSwapAmmFixtureSupport.testPoolSwap();
    DexRegistry localRegistry = new DexRegistry(List.of(new MuesliSwapAmm()));
    Path outDir = dir.resolve("muesli-out");

    long applied;
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
      applied =
          CntDexExportMain.exportDexRows(
              "mainnet",
              List.of(c.beforeBlock(), c.afterBlock()),
              new InMemoryIndex(),
              localRegistry,
              DexTransactionContextTradeDecoders.none(),
              List.of(),
              sink,
              Optional.of(Dex.MUESLISWAP_AMM));
    }

    assertEquals(2, applied);
    String pool = Files.readString(outDir.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
    assertTrue(pool.contains("\"dex\":\"MUESLISWAP_AMM\""), pool);
    assertTrue(pool.contains("\"pool_id\":\"" + c.after().poolId() + "\""), pool);
    assertTrue(pool.contains("\"reserve_a\":" + c.after().coin()), pool);
    assertTrue(pool.contains("\"reserve_b\":" + c.after().poolTokenQuantity()), pool);
    assertTrue(pool.contains("\"fee_numerator\":30"), pool);

    String swap = Files.readString(outDir.resolve("dex_swap.jsonl"), StandardCharsets.UTF_8);
    assertTrue(swap.contains("\"dex\":\"MUESLISWAP_AMM\""), swap);
    assertTrue(swap.contains("\"pool_id\":\"" + c.swap().poolId() + "\""), swap);
    assertTrue(swap.contains("\"amount_in\":" + c.swap().expectedAmountIn()), swap);
    assertTrue(swap.contains("\"amount_out\":" + c.swap().expectedAmountOut()), swap);
    assertTrue(swap.contains("\"tx_id\":\"" + c.swap().txId() + "\""), swap);
    assertTrue(swap.contains("\"order_ref\":\"\""), swap);
    assertFalse(
        Files.exists(outDir.resolve("dex_orderbook_fill.jsonl")),
        "AMM reserve-delta export must not write order-book fills");

    Path defaultRegistryOut = dir.resolve("muesli-default-registry-out");
    try (JsonEachRowSinks.DirectorySink sink =
        new JsonEachRowSinks.DirectorySink(defaultRegistryOut)) {
      CntDexExportMain.exportDexRows(
          "mainnet",
          List.of(c.beforeBlock(), c.afterBlock()),
          new InMemoryIndex(),
          DexTransactionContextTradeDecoders.none(),
          sink,
          Optional.of(Dex.MUESLISWAP_AMM));
    }
    assertFalse(
        Files.exists(defaultRegistryOut.resolve("dex_pool_state.jsonl")),
        "default mainnet registry must not export Muesli AMM pools");
    assertFalse(
        Files.exists(defaultRegistryOut.resolve("dex_swap.jsonl")),
        "default mainnet registry must not export Muesli AMM swaps");
  }

  @Test
  void dexExportHelperKeepsMuesliAmmLiquidityMovementsOutOfSwapRows(@TempDir Path dir)
      throws Exception {
    MuesliSwapAmmFixtureSupport.NonSwapCase withdraw =
        MuesliSwapAmmFixtureSupport.worldMobileWithdraw();
    MuesliSwapAmmFixtureSupport.NonSwapCase deposit = MuesliSwapAmmFixtureSupport.sundaeDeposit();
    DexRegistry localRegistry = new DexRegistry(List.of(new MuesliSwapAmm()));
    Path outDir = dir.resolve("muesli-non-swap-out");

    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
      CntDexExportMain.exportDexRows(
          "mainnet",
          List.of(
              withdraw.beforeBlock(),
              withdraw.afterBlock(),
              deposit.beforeBlock(),
              deposit.afterBlock()),
          new InMemoryIndex(),
          localRegistry,
          DexTransactionContextTradeDecoders.none(),
          List.of(),
          sink,
          Optional.of(Dex.MUESLISWAP_AMM));
    }

    String pool = Files.readString(outDir.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
    assertTrue(pool.contains("\"dex\":\"MUESLISWAP_AMM\""), pool);
    assertFalse(
        Files.exists(outDir.resolve("dex_swap.jsonl")),
        "same-sign Muesli liquidity movements must not export swap rows");
    assertFalse(
        Files.exists(outDir.resolve("dex_orderbook_fill.jsonl")),
        "AMM liquidity movements must not export order-book fills");
  }

  @Test
  void dexExportHelperKeepsSyntheticMuesliAmmOneSideDepositOutOfSwapRows(@TempDir Path dir)
      throws Exception {
    MuesliSwapAmmFixtureSupport.Case base = MuesliSwapAmmFixtureSupport.testPoolSwap();
    MuesliSwapAmmFixtureSupport.PoolFixture before = base.before();
    MuesliSwapAmmFixtureSupport.PoolFixture after =
        new MuesliSwapAmmFixtureSupport.PoolFixture(
            "44".repeat(32),
            Math.addExact(before.coin(), 1_000_000L),
            before.inlineDatum(),
            before.blockNo() + 1,
            before.poolNft(),
            before.poolToken(),
            before.poolTokenQuantity(),
            before.factory());
    MuesliSwapAmmFixtureSupport.NonSwapFixture oneSideDeposit =
        new MuesliSwapAmmFixtureSupport.NonSwapFixture(
            after.txId(),
            base.swap().slot(),
            after.blockNo(),
            before.poolId(),
            before.poolToken(),
            BigInteger.valueOf(1_000_000L),
            BigInteger.ZERO);
    MuesliSwapAmmFixtureSupport.NonSwapCase oneSideCase =
        new MuesliSwapAmmFixtureSupport.NonSwapCase(before, after, oneSideDeposit);
    DexRegistry localRegistry = new DexRegistry(List.of(new MuesliSwapAmm()));
    Path outDir = dir.resolve("muesli-one-side-out");

    long applied;
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
      applied =
          CntDexExportMain.exportDexRows(
              "mainnet",
              List.of(oneSideCase.beforeBlock(), oneSideCase.afterBlock()),
              new InMemoryIndex(),
              localRegistry,
              DexTransactionContextTradeDecoders.none(),
              List.of(),
              sink,
              Optional.of(Dex.MUESLISWAP_AMM));
    }

    assertEquals(2, applied);
    String pool = Files.readString(outDir.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
    assertEquals(2, pool.lines().count(), pool);
    assertTrue(pool.contains("\"dex\":\"MUESLISWAP_AMM\""), pool);
    assertTrue(pool.contains("\"pool_id\":\"" + before.poolId() + "\""), pool);
    assertTrue(pool.contains("\"reserve_a\":" + before.coin()), pool);
    assertTrue(pool.contains("\"reserve_a\":" + after.coin()), pool);
    assertTrue(pool.contains("\"reserve_b\":" + before.poolTokenQuantity()), pool);
    assertFalse(
        Files.exists(outDir.resolve("dex_swap.jsonl")),
        "synthetic Muesli one-side deposit must not export swap rows");
    assertFalse(
        Files.exists(outDir.resolve("dex_orderbook_fill.jsonl")),
        "AMM one-side deposit movement must not export order-book fills");
  }

  @Test
  void dexExportHelperWritesOrderBookFillRowsFromContextDecoder(@TempDir Path dir)
      throws Exception {
    IngestBlock block = minswapPoolBlock(300, 0xC3, 3, 0x30, 1_000_000L, 100);
    Path outDir = dir.resolve("orderbook-out");
    DexTransactionContextOrderBookFillDecoder decoder =
        (slot, blockNo, transaction, index) ->
            List.of(
                syntheticOrderBookFill(
                    slot, blockNo, HEX.formatHex(transaction.transaction().txId())));

    long applied;
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
      applied =
          CntDexExportMain.exportDexRows(
              "mainnet",
              List.of(block),
              new InMemoryIndex(),
              DexTransactionContextTradeDecoders.none(),
              List.of(decoder),
              sink,
              Optional.empty());
    }

    assertEquals(1, applied);
    String fill =
        Files.readString(outDir.resolve("dex_orderbook_fill.jsonl"), StandardCharsets.UTF_8);
    assertTrue(fill.contains("\"dex\":\"GENIUSYIELD\""), fill);
    assertTrue(
        fill.contains(
            "\"order_ref\":\""
                + HEX.formatHex(block.transactions().getFirst().transaction().txId())
                + "#0\""),
        fill);
    assertTrue(fill.contains("\"amount_in\":42"), fill);
    assertTrue(fill.contains("\"amount_out\":84"), fill);
    assertTrue(fill.contains("\"maker_fee\":1"), fill);
    assertTrue(fill.contains("\"oracle_metadata\":\"synthetic\""), fill);
    assertFalse(
        Files.exists(outDir.resolve("dex_swap.jsonl")), "order-book fill is not a swap row");
  }

  @Test
  void orderBookContextDecoderFailuresFailClosed(@TempDir Path dir) throws Exception {
    IngestBlock block = minswapPoolBlock(300, 0xC3, 3, 0x30, 1_000_000L, 100);
    Path outDir = dir.resolve("orderbook-fail-closed");
    DexTransactionContextOrderBookFillDecoder decoder =
        (slot, blockNo, transaction, index) -> {
          throw new IllegalArgumentException("malformed order-book context");
        };

    long applied;
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
      applied =
          CntDexExportMain.exportDexRows(
              "mainnet",
              List.of(block),
              new InMemoryIndex(),
              DexTransactionContextTradeDecoders.none(),
              List.of(decoder),
              sink,
              Optional.empty());
    }

    assertEquals(1, applied);
    assertTrue(
        Files.exists(outDir.resolve("dex_pool_state.jsonl")), "normal pool rows still write");
    assertFalse(
        Files.exists(outDir.resolve("dex_orderbook_fill.jsonl")),
        "malformed optional order-book context must not write a fill row");
  }

  @Test
  void dexFilterAppliesToOrderBookFillRows(@TempDir Path dir) throws Exception {
    IngestBlock block = minswapPoolBlock(300, 0xC3, 3, 0x30, 1_000_000L, 100);
    Path outDir = dir.resolve("orderbook-filtered");
    DexTransactionContextOrderBookFillDecoder decoder =
        (slot, blockNo, transaction, index) ->
            syntheticOrderBookFills(slot, blockNo, HEX.formatHex(transaction.transaction().txId()));

    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
      CntDexExportMain.exportDexRows(
          "mainnet",
          List.of(block),
          new InMemoryIndex(),
          DexTransactionContextTradeDecoders.none(),
          List.of(decoder),
          sink,
          Optional.of(Dex.MINSWAP_V1));
    }

    String pool = Files.readString(outDir.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
    assertTrue(pool.contains("\"dex\":\"MINSWAP_V1\""), pool);
    assertFalse(
        Files.exists(outDir.resolve("dex_orderbook_fill.jsonl")),
        "GENIUSYIELD order-book fill must respect a MINSWAP-only export filter");
  }

  @Test
  void dexFilterIncludesMatchingGeniusYieldOrderBookFillRows(@TempDir Path dir) throws Exception {
    assertDexFilterIncludesOnlyOrderBookFill(dir, Dex.GENIUSYIELD);
  }

  @Test
  void dexFilterIncludesMatchingMuesliSwapOrderBookFillRows(@TempDir Path dir) throws Exception {
    assertDexFilterIncludesOnlyOrderBookFill(dir, Dex.MUESLISWAP_ORDERBOOK);
  }

  @Test
  void sundaeFastBackfillExportsSparsePoolAndContextRows(@TempDir Path dir) throws Exception {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    FastSundaeIndex index = fastSundaeIndex(c);
    Path outDir = dir.resolve("fast-out");
    List<Long> requestedBlocks = new ArrayList<>();

    SundaeV3FastBackfill.Result result;
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
      result =
          SundaeV3FastBackfill.export(
              "mainnet",
              index,
              index::forEachPoolCandidate,
              index::forEachOrderCandidate,
              blockNo -> {
                requestedBlocks.add(blockNo);
                return blockNo == c.scoop().blockNo() ? Optional.of(c.block()) : Optional.empty();
              },
              sink);
    }

    assertEquals(3, result.poolCandidates());
    assertEquals(1, result.poolRows(), "only the current unspent pool output is exported");
    assertEquals(1, result.poolSpendingTxs());
    assertEquals(1, result.orderCandidates());
    assertEquals(1, result.swapOrderRows());
    assertEquals(1, result.spentOrderRows());
    assertEquals(1, result.candidateTxs());
    assertEquals(1, result.candidateBlocks());
    assertEquals(1, result.decodedBlocks());
    assertEquals(1, result.swapRows());
    assertEquals(
        c.tx().inputs().size() - 1,
        index.getMatchCalls(),
        "fast path should skip the known pool input ref");
    assertEquals(
        List.of(c.scoop().blockNo(), c.scoop().blockNo()),
        requestedBlocks,
        "pool-spend blocks are fetched for input inspection and swap decode");

    String pool = Files.readString(outDir.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
    assertTrue(pool.contains("\"dex\":\"SUNDAESWAP_V3\""), pool);
    assertTrue(pool.contains("\"tx_id\":\"" + c.scoop().txId() + "\""), pool);
    String swap = Files.readString(outDir.resolve("dex_swap.jsonl"), StandardCharsets.UTF_8);
    assertTrue(swap.contains("\"dex\":\"SUNDAESWAP_V3\""), swap);
    assertTrue(swap.contains("\"tx_id\":\"" + c.scoop().txId() + "\""), swap);
    assertTrue(
        swap.contains(
            "\"order_ref\":\"" + c.order().ref().txIdHex() + "#" + c.order().ref().index() + "\""),
        swap);
    assertTrue(swap.contains("\"order_gross_input\":" + c.order().offerAmount()), swap);
    assertTrue(swap.contains("\"order_min_output\":" + c.order().minimumReceiveAmount()), swap);
  }

  @Test
  void sundaeFastBackfillSummaryPersistsPhaseCounters(@TempDir Path dir) throws Exception {
    SundaeV3FastBackfill.Result result =
        new SundaeV3FastBackfill.Result(2, 1, 3, 4, 5, 6, 7, 8, 9, 10);

    CntDexExportMain.writeSundaeFastBackfillSummary(dir, result);

    String summary =
        Files.readString(
            dir.resolve(CntDexExportMain.SUNDAE_FAST_BACKFILL_SUMMARY), StandardCharsets.UTF_8);
    assertTrue(summary.contains("pool_candidates=2\n"), summary);
    assertTrue(summary.contains("pool_rows=1\n"), summary);
    assertTrue(summary.contains("pool_spending_txs=3\n"), summary);
    assertTrue(summary.contains("order_candidates=4\n"), summary);
    assertTrue(summary.contains("swap_order_rows=5\n"), summary);
    assertTrue(summary.contains("spent_order_rows=6\n"), summary);
    assertTrue(summary.contains("candidate_txs=7\n"), summary);
    assertTrue(summary.contains("candidate_blocks=8\n"), summary);
    assertTrue(summary.contains("decoded_blocks=9\n"), summary);
    assertTrue(summary.contains("swap_rows=10\n"), summary);
  }

  @Test
  void sundaeFastBackfillFailsWhenCandidateBlockIsMissing(@TempDir Path dir) {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    FastSundaeIndex index = fastSundaeIndex(c);

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () -> {
              try (JsonEachRowSinks.DirectorySink sink =
                  new JsonEachRowSinks.DirectorySink(dir.resolve("missing-block"))) {
                SundaeV3FastBackfill.export(
                    "mainnet",
                    index,
                    index::forEachPoolCandidate,
                    index::forEachOrderCandidate,
                    ignored -> Optional.empty(),
                    sink);
              }
            });
    assertTrue(ex.getMessage().contains("missing block " + c.scoop().blockNo()), ex.getMessage());
  }

  @Test
  void sundaeFastBackfillFailsWhenCandidateTxRecordIsMissing(@TempDir Path dir) {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    FastSundaeIndex index = fastSundaeIndex(c);
    index.removeTx(c.tx().txId());

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () -> {
              try (JsonEachRowSinks.DirectorySink sink =
                  new JsonEachRowSinks.DirectorySink(dir.resolve("missing-tx"))) {
                SundaeV3FastBackfill.export(
                    "mainnet",
                    index,
                    index::forEachSpentPoolCandidate,
                    index::forEachOrderCandidate,
                    blockNo -> Optional.of(c.block()),
                    sink);
              }
            });
    assertTrue(
        ex.getMessage().contains("missing tx record for Sundae pool spend"), ex.getMessage());
  }

  @Test
  void sundaeFastBackfillUsesSpendPointBlockLookupBeforeTxIndex(@TempDir Path dir)
      throws Exception {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    FastSundaeIndex index = fastSundaeIndex(c);
    index.removeTx(c.tx().txId());
    Path outDir = dir.resolve("point-lookup");

    SundaeV3FastBackfill.Result result;
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
      result =
          SundaeV3FastBackfill.export(
              "mainnet",
              index,
              index::forEachSpentPoolCandidate,
              index::forEachOrderCandidate,
              new SundaeV3FastBackfill.BlockLookup() {
                @Override
                public Optional<IngestBlock> block(long blockNo) {
                  return blockNo == c.scoop().blockNo() ? Optional.of(c.block()) : Optional.empty();
                }

                @Override
                public OptionalLong blockNo(IndexPoint point) {
                  return OptionalLong.of(c.scoop().blockNo());
                }
              },
              sink);
    }

    assertEquals(1, result.candidateTxs());
    assertEquals(1, result.poolSpendingTxs());
    assertEquals(1, result.candidateBlocks());
    assertEquals(1, result.swapRows());
    String swap = Files.readString(outDir.resolve("dex_swap.jsonl"), StandardCharsets.UTF_8);
    assertTrue(swap.contains("\"order_ref\":\"" + c.order().ref().txIdHex()), swap);
  }

  @Test
  void sundaeFastBackfillUsesCreatedPointBlockLookupBeforeTxIndex(@TempDir Path dir)
      throws Exception {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    FastSundaeIndex index = fastSundaeIndex(c);
    index.removeTx(c.tx().txId());
    Path outDir = dir.resolve("created-point-lookup");

    SundaeV3FastBackfill.MatchSource currentPoolOnly =
        consumer ->
            index.matchesByPolicy(SundaeSwapV3.poolPolicy()).stream()
                .filter(Match::isUnspent)
                .forEach(consumer);

    SundaeV3FastBackfill.Result result;
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
      result =
          SundaeV3FastBackfill.export(
              "mainnet",
              index,
              currentPoolOnly,
              index::forEachOrderCandidate,
              new SundaeV3FastBackfill.BlockLookup() {
                @Override
                public Optional<IngestBlock> block(long blockNo) {
                  return Optional.empty();
                }

                @Override
                public OptionalLong blockNo(IndexPoint point) {
                  return point.equals(c.block().point())
                      ? OptionalLong.of(c.scoop().blockNo())
                      : OptionalLong.empty();
                }
              },
              sink);
    }

    assertEquals(2, result.poolCandidates());
    assertEquals(1, result.poolRows());
    String pool = Files.readString(outDir.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
    assertTrue(pool.contains("\"dex\":\"SUNDAESWAP_V3\""), pool);
    assertTrue(pool.contains("\"tx_id\":\"" + c.scoop().txId() + "\""), pool);
  }

  @Test
  void dexExportHelperFiltersRowsToRequestedDex(@TempDir Path dir) throws Exception {
    SundaeSwapV3FixtureSupport.Case c = SundaeSwapV3FixtureSupport.nightUsdm();
    List<IngestBlock> blocks =
        List.of(
            minswapPoolBlock(100, 0xA1, 1, 0x10, 1_000_000L, 100),
            minswapPoolBlock(200, 0xB2, 2, 0x20, 1_100_000L, 91),
            c.block());

    Path sundaeOut = dir.resolve("sundae-only");
    long sundaeApplied;
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(sundaeOut)) {
      sundaeApplied =
          CntDexExportMain.exportDexRows(
              "mainnet",
              blocks,
              c.index(),
              DexTransactionContextTradeDecoders.sundaeSwapV3(),
              sink,
              Optional.of(Dex.SUNDAESWAP_V3));
    }

    assertEquals(3, sundaeApplied);
    String sundaePool =
        Files.readString(sundaeOut.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
    assertTrue(sundaePool.contains("\"dex\":\"SUNDAESWAP_V3\""), sundaePool);
    assertFalse(sundaePool.contains("\"dex\":\"MINSWAP_V1\""), sundaePool);
    String sundaeSwap =
        Files.readString(sundaeOut.resolve("dex_swap.jsonl"), StandardCharsets.UTF_8);
    assertTrue(sundaeSwap.contains("\"dex\":\"SUNDAESWAP_V3\""), sundaeSwap);
    assertFalse(sundaeSwap.contains("\"dex\":\"MINSWAP_V1\""), sundaeSwap);

    Path minswapOut = dir.resolve("minswap-only");
    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(minswapOut)) {
      CntDexExportMain.exportDexRows(
          "mainnet",
          blocks,
          c.index(),
          DexTransactionContextTradeDecoders.sundaeSwapV3(),
          sink,
          Optional.of(Dex.MINSWAP_V1));
    }

    String minswapPool =
        Files.readString(minswapOut.resolve("dex_pool_state.jsonl"), StandardCharsets.UTF_8);
    String minswapSwap =
        Files.readString(minswapOut.resolve("dex_swap.jsonl"), StandardCharsets.UTF_8);
    assertTrue(minswapPool.contains("\"dex\":\"MINSWAP_V1\""), minswapPool);
    assertTrue(minswapPool.contains("\"bid_fee_numerator\""), minswapPool);
    assertTrue(minswapPool.contains("\"ask_fee_numerator\""), minswapPool);
    assertTrue(minswapSwap.contains("\"dex\":\"MINSWAP_V1\""), minswapSwap);
    assertFalse(minswapPool.contains("\"dex\":\"SUNDAESWAP_V3\""), minswapPool);
    assertFalse(minswapSwap.contains("\"dex\":\"SUNDAESWAP_V3\""), minswapSwap);
  }

  private static String[] args(Path indexDir, Path outDir, Path workDir, String... extra) {
    String[] base =
        new String[] {
          "--network=mainnet",
          "--cnt-only",
          "--off-heap-index=" + indexDir,
          "--cnt-work-dir=" + workDir,
          "--out-dir=" + outDir
        };
    String[] args = new String[base.length + extra.length];
    System.arraycopy(base, 0, args, 0, base.length);
    System.arraycopy(extra, 0, args, base.length, extra.length);
    return args;
  }

  private static byte[] minTokenPolicy() {
    byte[] policy = new byte[28];
    policy[0] = (byte) 0xCC;
    return policy;
  }

  private static IngestBlock minswapPoolBlock(
      long slot, int hashFill, long blockNo, int txid, long ada, long min) {
    MultiAsset value =
        new MultiAsset(
            Map.of(
                new com.zw3rk.bean.ledger.conway.AssetId(
                    MIN_POOL_NFT_POLICY, "p".getBytes(StandardCharsets.UTF_8)),
                BigInteger.ONE,
                new com.zw3rk.bean.ledger.conway.AssetId(
                    MIN_TOKEN_POLICY, "MIN".getBytes(StandardCharsets.UTF_8)),
                BigInteger.valueOf(min)));
    Transaction.Output out = Fixtures.assetOut(Fixtures.baseAddress(0x09, 0x09), ada, value);
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        blockNo,
        List.of(Fixtures.btx(Fixtures.tx(txid, List.of(), List.of(out)))));
  }

  private static DexOrderBookFill syntheticOrderBookFill(long slot, long blockNo, String txId) {
    return syntheticOrderBookFill(Dex.GENIUSYIELD, slot, blockNo, txId, 0);
  }

  private static List<DexOrderBookFill> syntheticOrderBookFills(
      long slot, long blockNo, String txId) {
    return List.of(
        syntheticOrderBookFill(Dex.GENIUSYIELD, slot, blockNo, txId, 0),
        syntheticOrderBookFill(Dex.MUESLISWAP_ORDERBOOK, slot, blockNo, txId, 1));
  }

  private static DexOrderBookFill syntheticOrderBookFill(
      Dex dex, long slot, long blockNo, String txId, int fillIndex) {
    return new DexOrderBookFill(
        dex,
        txId,
        txId + "#" + fillIndex,
        fillIndex,
        "synthetic",
        "apply",
        "config#0",
        Optional.empty(),
        BigInteger.valueOf(42),
        Optional.of(new AssetId(MIN_TOKEN_POLICY, "MIN".getBytes(StandardCharsets.UTF_8))),
        BigInteger.valueOf(84),
        BigInteger.ONE,
        BigInteger.TWO,
        BigInteger.valueOf(3),
        "addr_test1synthetic",
        txId + "#1",
        txId + "#2",
        "synthetic",
        slot,
        blockNo);
  }

  private static void assertDexFilterIncludesOnlyOrderBookFill(Path dir, Dex dex)
      throws IOException {
    IngestBlock block = minswapPoolBlock(300, 0xC3, 3, 0x30, 1_000_000L, 100);
    Path outDir = dir.resolve("orderbook-filter-" + dex.name().toLowerCase());
    DexTransactionContextOrderBookFillDecoder decoder =
        (slot, blockNo, transaction, index) ->
            syntheticOrderBookFills(slot, blockNo, HEX.formatHex(transaction.transaction().txId()));

    try (JsonEachRowSinks.DirectorySink sink = new JsonEachRowSinks.DirectorySink(outDir)) {
      CntDexExportMain.exportDexRows(
          "mainnet",
          List.of(block),
          new InMemoryIndex(),
          DexTransactionContextTradeDecoders.none(),
          List.of(decoder),
          sink,
          Optional.of(dex));
    }

    assertFalse(
        Files.exists(outDir.resolve("dex_pool_state.jsonl")),
        "order-book DEX filter must not leak Minswap pool rows");
    assertFalse(
        Files.exists(outDir.resolve("dex_swap.jsonl")),
        "order-book DEX filter must not write swap rows");
    String fill =
        Files.readString(outDir.resolve("dex_orderbook_fill.jsonl"), StandardCharsets.UTF_8);
    assertTrue(fill.contains("\"dex\":\"" + dex.name() + "\""), fill);
    Dex other = dex == Dex.GENIUSYIELD ? Dex.MUESLISWAP_ORDERBOOK : Dex.GENIUSYIELD;
    assertFalse(fill.contains("\"dex\":\"" + other.name() + "\""), fill);
  }

  private static FastSundaeIndex fastSundaeIndex(SundaeSwapV3FixtureSupport.Case c) {
    FastSundaeIndex index = new FastSundaeIndex();
    Match spentPool =
        c.pool().match().withSpend(new Match.Spend(c.block().point(), c.tx().txId(), 0, null));
    index.addPoolCandidate(spentPool);
    Match spentOrder =
        c.order().match().withSpend(new Match.Spend(c.block().point(), c.tx().txId(), 0, null));
    index.addOrderCandidate(spentOrder);
    index.addPoolCandidate(outputMatch(c.tx(), 0, c.tx().outputs().get(0), c.block()));
    index.addPoolCandidate(nonPoolSamePolicyMatch());
    index.addTx(
        c.pool().ref().txId(),
        new TxRecord(c.pool().match().createdAt(), c.scoop().blockNo() - 57, 0));
    index.addTx(c.tx().txId(), new TxRecord(c.block().point(), c.scoop().blockNo(), 0));
    return index;
  }

  private static Match outputMatch(
      Transaction tx, int outputIndex, Transaction.Output output, IngestBlock block) {
    Transaction.Output.OutputDatum outputDatum = output.datum();
    Match.DatumRef datum = Match.DatumRef.NONE;
    if (outputDatum != null && outputDatum.inline() != null) {
      datum = Match.DatumRef.ofInline(Blake2b.hash256(outputDatum.inline()), outputDatum.inline());
    } else if (outputDatum != null && outputDatum.hash() != null) {
      datum = Match.DatumRef.ofHash(outputDatum.hash());
    }
    return Match.created(
        new OutputRef(tx.txId(), outputIndex),
        0,
        output.address(),
        output.value().coin(),
        KalxasFixtures.fromLedger(output.value().multiAsset()),
        datum,
        output.referenceScriptHash(),
        block.point());
  }

  private static Match nonPoolSamePolicyMatch() {
    AssetId asset = new AssetId(SundaeSwapV3.poolPolicy(), "BAD".getBytes(StandardCharsets.UTF_8));
    return Match.created(
        new OutputRef(Fixtures.txId(0x5A), 0),
        0,
        Fixtures.baseAddress(0x0A, 0x0B),
        2_000_000L,
        KalxasFixtures.oneAsset(asset, 1),
        Match.DatumRef.NONE,
        null,
        Fixtures.point(101, 0x5B));
  }

  private static final class FastSundaeIndex implements QueryIndex {
    private final Map<OutputRef, Match> matches = new LinkedHashMap<>();
    private final Map<String, TxRecord> txs = new LinkedHashMap<>();
    private final List<Match> poolCandidates = new ArrayList<>();
    private final List<Match> orderCandidates = new ArrayList<>();
    private int getMatchCalls;

    void add(Match match) {
      matches.put(match.ref(), match);
    }

    void addPoolCandidate(Match match) {
      add(match);
      poolCandidates.add(match);
    }

    void addOrderCandidate(Match match) {
      add(match);
      orderCandidates.add(match);
    }

    void addTx(byte[] txId, TxRecord record) {
      txs.put(HEX.formatHex(txId), record);
    }

    void removeTx(byte[] txId) {
      txs.remove(HEX.formatHex(txId));
    }

    void forEachPoolCandidate(Consumer<Match> consumer) {
      poolCandidates.forEach(consumer);
    }

    void forEachSpentPoolCandidate(Consumer<Match> consumer) {
      poolCandidates.stream().filter(match -> !match.isUnspent()).forEach(consumer);
    }

    void forEachOrderCandidate(Consumer<Match> consumer) {
      orderCandidates.forEach(consumer);
    }

    int getMatchCalls() {
      return getMatchCalls;
    }

    @Override
    public Optional<IndexPoint> tip() {
      return Optional.empty();
    }

    @Override
    public int matchCount() {
      return matches.size();
    }

    @Override
    public Optional<Match> getMatch(OutputRef ref) {
      getMatchCalls++;
      return Optional.ofNullable(matches.get(ref));
    }

    @Override
    public List<Match> matchesByAddress(byte[] address) {
      return List.of();
    }

    @Override
    public List<Match> matchesByPaymentCredential(Credential cred) {
      return orderCandidates.stream()
          .filter(match -> cred.equals(LedgerAddressAdapter.paymentCredentialOf(match.address())))
          .toList();
    }

    @Override
    public List<Match> matchesByStakeCredential(Credential cred) {
      return List.of();
    }

    @Override
    public List<Match> matchesByAsset(AssetId asset) {
      return List.of();
    }

    @Override
    public List<Match> matchesByPolicy(byte[] policyId) {
      return poolCandidates.stream()
          .filter(
              match ->
                  match.assets().quantities().keySet().stream()
                      .anyMatch(asset -> java.util.Arrays.equals(asset.policyId(), policyId)))
          .toList();
    }

    @Override
    public List<Match> createdBy(byte[] txId) {
      return List.of();
    }

    @Override
    public List<Match> spentBy(byte[] txId) {
      return matches.values().stream()
          .filter(
              match ->
                  match
                      .spent()
                      .map(spend -> java.util.Arrays.equals(spend.spendingTxId(), txId))
                      .orElse(false))
          .toList();
    }

    @Override
    public Optional<byte[]> datum(byte[] hash) {
      return Optional.empty();
    }

    @Override
    public Optional<ScriptEntry> script(byte[] hash) {
      return Optional.empty();
    }

    @Override
    public List<MetadataEntry> metadata(long slot) {
      return List.of();
    }

    @Override
    public Optional<TxRecord> tx(byte[] txId) {
      return Optional.ofNullable(txs.get(HEX.formatHex(txId)));
    }

    @Override
    public BigInteger assetSupply(AssetId asset) {
      return BigInteger.ZERO;
    }

    @Override
    public OptionalLong assetFirstMintSlot(AssetId asset) {
      return OptionalLong.empty();
    }

    @Override
    public List<AssetId> mintedAssets() {
      return List.of();
    }

    @Override
    public List<Match> allMatches() {
      return List.copyOf(matches.values());
    }
  }

  private static void buildOneAssetIndex(Path indexDir, AssetId asset) throws IOException {
    try (OffHeapIndex index = new OffHeapIndex(indexDir, 4096, 10)) {
      index.apply(
          new IngestBlock(
              Fixtures.point(100, 0xA1),
              1,
              List.of(
                  Fixtures.btx(
                      Fixtures.txMint(
                          0x10,
                          List.of(),
                          List.of(
                              Fixtures.assetOut(
                                  Fixtures.baseAddress(0x01, 0x02),
                                  2_000_000L,
                                  KalxasFixtures.toLedger(KalxasFixtures.oneAsset(asset, 7)))),
                          KalxasFixtures.toLedger(KalxasFixtures.oneAsset(asset, 7)))))));
      index.compact();
    }
  }

  private static void buildOneAssetRocksIndex(Path indexDir, AssetId asset) throws IOException {
    try (RocksDbIndex index = RocksDbIndex.open(indexDir)) {
      index.apply(
          new IngestBlock(
              Fixtures.point(100, 0xA1),
              1,
              List.of(
                  Fixtures.btx(
                      Fixtures.txMint(
                          0x10,
                          List.of(),
                          List.of(
                              Fixtures.assetOut(
                                  Fixtures.baseAddress(0x01, 0x02),
                                  2_000_000L,
                                  KalxasFixtures.toLedger(KalxasFixtures.oneAsset(asset, 7)))),
                          KalxasFixtures.toLedger(KalxasFixtures.oneAsset(asset, 7)))))));
    }
  }

  private static void buildOneAssetRocksCheckpoint(Path indexDir, Path checkpointDir, AssetId asset)
      throws IOException {
    try (RocksDbIndex index = RocksDbIndex.open(indexDir)) {
      index.apply(
          new IngestBlock(
              Fixtures.point(100, 0xA1),
              1,
              List.of(
                  Fixtures.btx(
                      Fixtures.txMint(
                          0x10,
                          List.of(),
                          List.of(
                              Fixtures.assetOut(
                                  Fixtures.baseAddress(0x01, 0x02),
                                  2_000_000L,
                                  KalxasFixtures.toLedger(KalxasFixtures.oneAsset(asset, 7)))),
                          KalxasFixtures.toLedger(KalxasFixtures.oneAsset(asset, 7)))))));
      // Freeze the tip on the live writer, then let the export open the checkpoint read-only.
      index.checkpoint(checkpointDir);
    }
  }

  private static void assertCntOnlyOutput(Path outDir) throws IOException {
    assertTrue(Files.exists(outDir.resolve("cnt_asset.jsonl")), "CNT output is written");
    assertFalse(Files.exists(outDir.resolve("cnt_asset.jsonl.tmp")), "CNT tmp is finalized");
    assertFalse(
        Files.exists(outDir.resolve("cnt_asset_metadata.jsonl")), "metadata export is opt-in");
    assertFalse(
        Files.exists(outDir.resolve("cnt_asset_metadata.jsonl.tmp")), "metadata tmp is opt-in");
    assertFalse(Files.exists(outDir.resolve("dex_pool_state.jsonl")), "no pool-state export");
    assertFalse(Files.exists(outDir.resolve("dex_pool_state.jsonl.tmp")), "no pool-state tmp");
    assertFalse(Files.exists(outDir.resolve("dex_swap.jsonl")), "no swap export");
    assertFalse(Files.exists(outDir.resolve("dex_swap.jsonl.tmp")), "no swap tmp");
    assertFalse(
        Files.exists(outDir.resolve("dex_orderbook_fill.jsonl")), "no order-book fill export");
    assertFalse(
        Files.exists(outDir.resolve("dex_orderbook_fill.jsonl.tmp")), "no order-book fill tmp");
  }

  private static String cip26Mapping(AssetId asset) {
    return "{"
        + "\"subject\":\""
        + Cip26Registry.subjectOf(asset)
        + "\","
        + "\"name\":{\"value\":\"Bean Token\",\"sequenceNumber\":0,\"signatures\":[]},"
        + "\"ticker\":{\"value\":\"BEAN\",\"sequenceNumber\":0,\"signatures\":[]},"
        + "\"decimals\":{\"value\":6,\"sequenceNumber\":0,\"signatures\":[]}"
        + "}";
  }

  private static String captureErr(ThrowingRunnable action) throws Exception {
    PrintStream previous = System.err;
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (PrintStream capture = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      System.setErr(capture);
      try {
        action.run();
      } finally {
        System.setErr(previous);
      }
    }
    return bytes.toString(StandardCharsets.UTF_8);
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
