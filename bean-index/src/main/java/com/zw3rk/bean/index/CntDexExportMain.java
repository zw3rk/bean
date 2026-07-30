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

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.analytics.JsonEachRowSinks;
import com.zw3rk.bean.index.cnt.Cip26Registry;
import com.zw3rk.bean.index.cnt.CntAssetRows;
import com.zw3rk.bean.index.dex.DexBlockFoldProjection;
import com.zw3rk.bean.index.dex.DexRegistry;
import com.zw3rk.bean.index.dex.DexTransactionContextOrderBookFillDecoder;
import com.zw3rk.bean.index.dex.DexTransactionContextOrderBookFillDecoders;
import com.zw3rk.bean.index.dex.DexTransactionContextTradeDecoder;
import com.zw3rk.bean.index.dex.DexTransactionContextTradeDecoders;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.MultiEraBlockDecoder;
import com.zw3rk.bean.index.projection.ProjectionContext;
import com.zw3rk.bean.index.projection.ProjectionRunners;
import com.zw3rk.bean.index.projection.ProjectionSink;
import com.zw3rk.bean.index.projection.ProjectionTableSpecs;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import com.zw3rk.bean.storage.api.SettledBlockReader.Block;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Collectors;

/** Settled-chain CNT/DEX exporter for the Kalxas ClickHouse cache. */
public final class CntDexExportMain {
  static final String SUNDAE_FAST_BACKFILL_SUMMARY = "sundae-v3-fast-backfill.properties";
  static final String RANGE_DIAGNOSTIC_SUMMARY = "range-diagnostic.properties";

  private CntDexExportMain() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> opts = parse(args);
    String network = required(opts, "--network");
    boolean cntOnly = opts.containsKey("--cnt-only");
    boolean dexOnly = opts.containsKey("--dex-only");
    Optional<Dex> dexFilter = dexFilter(opts);
    boolean sundaeContextTrades = opts.containsKey("--experimental-sundae-v3-context-trades");
    boolean sundaeFastBackfill = opts.containsKey("--sundae-v3-fast-backfill");
    boolean tokenMetadata = opts.containsKey("--token-metadata");
    BlockRange blockRange = blockRange(opts);
    boolean rangeDiagnostic = opts.containsKey("--range-diagnostic");
    validateMode(
        network,
        cntOnly,
        dexOnly,
        dexFilter,
        sundaeContextTrades,
        sundaeFastBackfill,
        tokenMetadata,
        blockRange,
        rangeDiagnostic);

    Path immutableDb = optionalPath(opts.get("--immutabledb"));
    if (!cntOnly && immutableDb == null) {
      throw new IllegalArgumentException("missing --immutabledb");
    }
    Path cip26Dir = optionalPath(opts.get("--cip26-dir"));
    Cip26Registry cip26 = dexOnly ? new Cip26Registry() : cip26(cip26Dir);
    Path offHeapIndex = optionalPath(opts.get("--off-heap-index"));
    // Source selection (ADR-0039, Track B4 flipped): --rocksdb-index is the PRIMARY CNT source (the
    // live serving node's precomputed ASSET_HOLDER_COUNT / ASSET_SUPPLY / ASSET_FIRST_MINT
    // projections — no holder sort-merge, no 487 GB LSM); --off-heap-index is the explicit LSM
    // FALLBACK + byte-identical oracle. The two are mutually exclusive to keep selection
    // unambiguous.
    // The binary keeps both flags neutral (no guessed default RocksDB path — it is
    // deployment-specific); the ops wrappers (scripts/cip26-cnt-reload.sh,
    // scripts/sundae-v3-backfill-load.sh, scripts/wingriders-v2-backfill-load.sh) own the RocksDB
    // default, so the fallback is a pure flag/env swap. --sundae-v3-fast-backfill now accepts
    // EITHER
    // --rocksdb-index (a by-policy candidate scan over the live node's BY_POLICY CF, secondary
    // mode)
    // OR --off-heap-index (the LSM equivalent); see the fast-backfill branch below.
    Path rocksDbIndex = optionalPath(opts.get("--rocksdb-index"));
    RocksDbReadView.Mode rocksReadMode = rocksReadMode(opts);
    Path rocksCheckpointDir = optionalPath(opts.get("--rocksdb-checkpoint-dir"));
    // Checkpoint mode (ADR-0039 §5.2, B3 option (a)): read a frozen Checkpoint.createCheckpoint
    // snapshot dir opened read-only — the tip-aligned, byte-exact diff source. The checkpoint is an
    // independent store, so it IS the RocksDB source; --rocksdb-index must NOT also be given.
    if (rocksReadMode == RocksDbReadView.Mode.CHECKPOINT) {
      if (rocksCheckpointDir == null) {
        throw new IllegalArgumentException(
            "--rocksdb-read-mode=checkpoint requires --rocksdb-checkpoint-dir=<snapshot dir>");
      }
      if (rocksDbIndex != null) {
        throw new IllegalArgumentException(
            "--rocksdb-read-mode=checkpoint reads --rocksdb-checkpoint-dir; do not also pass"
                + " --rocksdb-index");
      }
      rocksDbIndex = rocksCheckpointDir;
    } else if (rocksCheckpointDir != null) {
      throw new IllegalArgumentException(
          "--rocksdb-checkpoint-dir requires --rocksdb-read-mode=checkpoint");
    }
    if (rocksDbIndex != null && offHeapIndex != null) {
      throw new IllegalArgumentException(
          "set only one of --rocksdb-index (primary) or --off-heap-index (LSM fallback)");
    }
    Path rocksSecondaryDir = optionalPath(opts.get("--rocksdb-secondary-dir"));
    if (dexOnly
        && dexFilter.filter(Dex.WINGRIDERS_V2::equals).isPresent()
        && offHeapIndex == null
        && rocksDbIndex == null) {
      throw new IllegalArgumentException(
          "--dex=WINGRIDERS_V2 requires --off-heap-index=<dir> or --rocksdb-index=<dir> to resolve"
              + " datum-hash pool outputs");
    }
    List<DexTransactionContextTradeDecoder> contextTradeDecoders =
        sundaeContextTrades
            ? DexTransactionContextTradeDecoders.sundaeSwapV3()
            : DexTransactionContextTradeDecoders.none();
    List<DexTransactionContextOrderBookFillDecoder> contextOrderBookFillDecoders =
        DexTransactionContextOrderBookFillDecoders.none();

    // The CIP-25 fold spill (OnDiskCip25Records) is built ONLY when we actually fold the
    // ImmutableDB
    // for metadata - i.e. the DEX(+metadata) path (`!cntOnly`). With --rocksdb-index the
    // CNT+metadata
    // emit instead reads CIP-25 straight from the maintained ASSET_CIP25 CF (fold-free, #96), so
    // `--cnt-only --token-metadata --rocksdb-index` opens no ImmutableDB at all; see the emit's
    // selectRocksMetadataSource. The spill stays in bounded heap for the fold path (~10M assets).
    boolean wantMetadata = tokenMetadata && !cntOnly && !sundaeFastBackfill;
    Path metadataWorkDir = wantMetadata ? metadataWorkDir(opts, offHeapIndex, immutableDb) : null;
    try (JsonEachRowSinks.RowSink rowSink = sink(opts);
        OnDiskCip25Records assetMetadata =
            wantMetadata ? OnDiskCip25Records.create(metadataWorkDir) : null;
        RocksDbReadView rocksView = openRocksView(rocksDbIndex, rocksReadMode, rocksSecondaryDir)) {
      ProjectionSink projectionSink = ProjectionSink.rowSink(rowSink);
      InMemoryIndex memoryIndex = null;
      long applied = 0;
      if (!cntOnly) {
        if (sundaeFastBackfill) {
          // The candidate index may be the LSM (--off-heap-index) OR the live node's RocksDB store
          // (--rocksdb-index, already opened as rocksView): SundaeV3FastBackfill narrows the pool
          // scan to the pool policy on either backend, byte-identically. The ImmutableDB is still
          // required for the block/slot lookups (the spend/scoop blocks it decodes).
          if (offHeapIndex == null && rocksView == null) {
            throw new IllegalArgumentException(
                "--sundae-v3-fast-backfill requires a pre-built candidate index:"
                    + " --rocksdb-index=<dir> (secondary) or --off-heap-index=<dir> (LSM)");
          }
          try (SettledBlockReader db = SettledBlockReader.open(immutableDb);
              OffHeapIndex offHeap =
                  offHeapIndex != null ? OffHeapIndex.openExisting(offHeapIndex) : null) {
            QueryIndex index = offHeap != null ? offHeap : rocksView;
            SundaeV3FastBackfill.BlockLookup blocks =
                new SundaeV3FastBackfill.BlockLookup() {
                  @Override
                  public Optional<IngestBlock> block(long blockNo) {
                    return db.read(blockNo).flatMap(MultiEraBlockDecoder.allEras()::decode);
                  }

                  @Override
                  public OptionalLong blockNo(IndexPoint point) {
                    return db.blockNumber(point.hash());
                  }
                };
            SundaeV3FastBackfill.Result result =
                SundaeV3FastBackfill.export(network, index, blocks, rowSink);
            writeSundaeFastBackfillSummary(opts, result);
            applied = result.decodedBlocks();
            System.out.println(
                "[cnt-dex-export] fast_sundae_v3"
                    + " pool_candidates="
                    + result.poolCandidates()
                    + " pool_rows="
                    + result.poolRows()
                    + " pool_spending_txs="
                    + result.poolSpendingTxs()
                    + " order_candidates="
                    + result.orderCandidates()
                    + " swap_order_rows="
                    + result.swapOrderRows()
                    + " spent_order_rows="
                    + result.spentOrderRows()
                    + " candidate_txs="
                    + result.candidateTxs()
                    + " candidate_blocks="
                    + result.candidateBlocks()
                    + " decoded_blocks="
                    + result.decodedBlocks()
                    + " swap_rows="
                    + result.swapRows());
          }
        } else {
          try (SettledBlockReader db = SettledBlockReader.open(immutableDb);
              OffHeapIndex contextOffHeap =
                  (offHeapIndex != null && (sundaeContextTrades || needsPoolDatumIndex(dexFilter)))
                      ? OffHeapIndex.openExisting(offHeapIndex)
                      : null) {
            boolean hasContextDecoders =
                !contextTradeDecoders.isEmpty() || !contextOrderBookFillDecoders.isEmpty();
            // When --rocksdb-index is set, the RocksDB read view is the pre-built context index for
            // datum-hash pool / context-trade resolution; no in-fold InMemoryIndex replay is
            // needed.
            InMemoryIndex replayMemoryIndex =
                rocksView == null
                        && offHeapIndex == null
                        && (!dexOnly || hasContextDecoders || needsPoolDatumIndex(dexFilter))
                    ? new InMemoryIndex()
                    : null;
            memoryIndex = replayMemoryIndex;
            QueryIndex contextIndex =
                rocksView != null
                    ? rocksView
                    : (contextOffHeap != null ? contextOffHeap : replayMemoryIndex);
            DexBlockFoldProjection dexProjection =
                new DexBlockFoldProjection(
                    DexRegistry.forNetwork(network),
                    contextIndex,
                    contextTradeDecoders,
                    contextOrderBookFillDecoders,
                    dexFilter);
            ProjectionContext dexContext = projectionContext(network, contextIndex);
            applied =
                runDexBackfill(
                    db,
                    block -> {
                      if (replayMemoryIndex != null) {
                        replayMemoryIndex.apply(block);
                      }
                      if (assetMetadata != null) {
                        assetMetadata.apply(block);
                      }
                      dexProjection.apply(dexContext, block, projectionSink);
                    },
                    blockRange);
            if (rangeDiagnostic) {
              writeRangeDiagnosticSummary(opts, blockRange, dexFilter.orElseThrow(), applied);
            }
          }
        }
      } else if (offHeapIndex == null && rocksView == null) {
        throw new IllegalArgumentException(
            "--cnt-only requires --off-heap-index=<dir> or --rocksdb-index=<dir>");
      }

      // Compact the CIP-25 spill to one run before the emit does per-asset point lookups.
      if (assetMetadata != null) {
        assetMetadata.seal();
      }

      int cntRows = 0;
      int metadataRows = 0;
      if (!dexOnly) {
        if (rocksView != null) {
          // RocksDB primary (ADR-0039): the CNT emit reads the maintained ASSET_HOLDER_COUNT /
          // ASSET_SUPPLY / ASSET_FIRST_MINT projections directly — no holder-count sort-merge.
          cntRows = writeCntRowsFromRocksDb(network, rocksView, cip26, projectionSink);
          if (tokenMetadata) {
            // Fold-free (#96): CIP-25 from the ASSET_CIP25 CF when it is current, else the folded
            // spill (DEX+metadata path), else fail fast (--cnt-only with an un-backfilled CF).
            Cip25RecordSource metadataSource = selectRocksMetadataSource(rocksView, assetMetadata);
            metadataRows =
                writeMetadataRows(network, rocksView, metadataSource, cip26, projectionSink);
          }
        } else if (offHeapIndex == null) {
          cntRows = writeCntRows(network, memoryIndex, cip26, projectionSink);
          if (tokenMetadata) {
            metadataRows =
                writeMetadataRows(network, memoryIndex, assetMetadata, cip26, projectionSink);
          }
        } else {
          cntRows = writeCntRowsFromOffHeap(network, offHeapIndex, cip26, projectionSink, opts);
          if (tokenMetadata) {
            metadataRows =
                writeMetadataRowsFromOffHeap(
                    network, offHeapIndex, assetMetadata, cip26, projectionSink);
          }
        }
        warnMissingCip26(cip26Dir, cntRows);
      }
      System.out.println(
          "[cnt-dex-export] network="
              + network
              + dexFilter.map(d -> " dex=" + d.name()).orElse("")
              + " blocks="
              + applied
              + " cnt_asset_rows="
              + cntRows
              + " cnt_asset_metadata_rows="
              + metadataRows);
    }
  }

  static void writeSundaeFastBackfillSummary(
      Map<String, String> opts, SundaeV3FastBackfill.Result result) throws IOException {
    String outDir = opts.get("--out-dir");
    if (outDir == null) {
      return;
    }
    writeSundaeFastBackfillSummary(Path.of(outDir), result);
  }

  static void writeSundaeFastBackfillSummary(Path outDir, SundaeV3FastBackfill.Result result)
      throws IOException {
    Files.createDirectories(outDir);
    Files.writeString(
        outDir.resolve(SUNDAE_FAST_BACKFILL_SUMMARY),
        "pool_candidates="
            + result.poolCandidates()
            + "\n"
            + "pool_rows="
            + result.poolRows()
            + "\n"
            + "pool_spending_txs="
            + result.poolSpendingTxs()
            + "\n"
            + "order_candidates="
            + result.orderCandidates()
            + "\n"
            + "swap_order_rows="
            + result.swapOrderRows()
            + "\n"
            + "spent_order_rows="
            + result.spentOrderRows()
            + "\n"
            + "candidate_txs="
            + result.candidateTxs()
            + "\n"
            + "candidate_blocks="
            + result.candidateBlocks()
            + "\n"
            + "decoded_blocks="
            + result.decodedBlocks()
            + "\n"
            + "swap_rows="
            + result.swapRows()
            + "\n",
        StandardCharsets.UTF_8);
  }

  static void writeRangeDiagnosticSummary(
      Map<String, String> opts, BlockRange blockRange, Dex dex, long applied) throws IOException {
    String outDir = opts.get("--out-dir");
    if (outDir == null) {
      return;
    }
    Files.createDirectories(Path.of(outDir));
    Path summary = Path.of(outDir).resolve(RANGE_DIAGNOSTIC_SUMMARY);
    Files.writeString(
        summary,
        "range_complete=false\n"
            + "range_mode=diagnostic_unseeded\n"
            + "production_load_evidence=false\n"
            + "cnt_rows_allowed=false\n"
            + "dex="
            + dex.name()
            + "\n"
            + "from_block_no="
            + blockRange.from().stream().mapToObj(Long::toString).findFirst().orElse("")
            + "\n"
            + "to_block_no="
            + blockRange.to().stream().mapToObj(Long::toString).findFirst().orElse("")
            + "\n"
            + "blocks_applied="
            + applied
            + "\n",
        StandardCharsets.UTF_8);
    System.out.println(
        "[cnt-dex-export] range_complete=false range_mode=diagnostic_unseeded"
            + " production_load_evidence=false"
            + " dex="
            + dex.name()
            + " blocks="
            + applied);
  }

  static long exportDexRows(
      String network,
      Iterable<IngestBlock> blocks,
      QueryIndex contextIndex,
      List<DexTransactionContextTradeDecoder> contextTradeDecoders,
      JsonEachRowSinks.RowSink sink) {
    return exportDexRows(
        network, blocks, contextIndex, contextTradeDecoders, ProjectionSink.rowSink(sink));
  }

  static long exportDexRows(
      String network,
      Iterable<IngestBlock> blocks,
      QueryIndex contextIndex,
      List<DexTransactionContextTradeDecoder> contextTradeDecoders,
      ProjectionSink sink) {
    return exportDexRows(
        network,
        blocks,
        contextIndex,
        contextTradeDecoders,
        DexTransactionContextOrderBookFillDecoders.none(),
        sink,
        Optional.empty());
  }

  static long exportDexRows(
      String network,
      Iterable<IngestBlock> blocks,
      QueryIndex contextIndex,
      List<DexTransactionContextTradeDecoder> contextTradeDecoders,
      JsonEachRowSinks.RowSink sink,
      Optional<Dex> dexFilter) {
    return exportDexRows(
        network,
        blocks,
        contextIndex,
        contextTradeDecoders,
        ProjectionSink.rowSink(sink),
        dexFilter);
  }

  static long exportDexRows(
      String network,
      Iterable<IngestBlock> blocks,
      QueryIndex contextIndex,
      List<DexTransactionContextTradeDecoder> contextTradeDecoders,
      ProjectionSink sink,
      Optional<Dex> dexFilter) {
    return exportDexRows(
        network,
        blocks,
        contextIndex,
        contextTradeDecoders,
        DexTransactionContextOrderBookFillDecoders.none(),
        sink,
        dexFilter);
  }

  static long exportDexRows(
      String network,
      Iterable<IngestBlock> blocks,
      QueryIndex contextIndex,
      List<DexTransactionContextTradeDecoder> contextTradeDecoders,
      List<DexTransactionContextOrderBookFillDecoder> contextOrderBookFillDecoders,
      JsonEachRowSinks.RowSink sink,
      Optional<Dex> dexFilter) {
    return exportDexRows(
        network,
        blocks,
        contextIndex,
        contextTradeDecoders,
        contextOrderBookFillDecoders,
        ProjectionSink.rowSink(sink),
        dexFilter);
  }

  static long exportDexRows(
      String network,
      Iterable<IngestBlock> blocks,
      QueryIndex contextIndex,
      List<DexTransactionContextTradeDecoder> contextTradeDecoders,
      List<DexTransactionContextOrderBookFillDecoder> contextOrderBookFillDecoders,
      ProjectionSink sink,
      Optional<Dex> dexFilter) {
    return exportDexRows(
        network,
        blocks,
        contextIndex,
        DexRegistry.forNetwork(network),
        contextTradeDecoders,
        contextOrderBookFillDecoders,
        sink,
        dexFilter);
  }

  static long exportDexRows(
      String network,
      Iterable<IngestBlock> blocks,
      QueryIndex contextIndex,
      DexRegistry registry,
      List<DexTransactionContextTradeDecoder> contextTradeDecoders,
      List<DexTransactionContextOrderBookFillDecoder> contextOrderBookFillDecoders,
      JsonEachRowSinks.RowSink sink,
      Optional<Dex> dexFilter) {
    return exportDexRows(
        network,
        blocks,
        contextIndex,
        registry,
        contextTradeDecoders,
        contextOrderBookFillDecoders,
        ProjectionSink.rowSink(sink),
        dexFilter);
  }

  static long exportDexRows(
      String network,
      Iterable<IngestBlock> blocks,
      QueryIndex contextIndex,
      DexRegistry registry,
      List<DexTransactionContextTradeDecoder> contextTradeDecoders,
      List<DexTransactionContextOrderBookFillDecoder> contextOrderBookFillDecoders,
      ProjectionSink sink,
      Optional<Dex> dexFilter) {
    DexBlockFoldProjection projection =
        new DexBlockFoldProjection(
            registry, contextIndex, contextTradeDecoders, contextOrderBookFillDecoders, dexFilter);
    return ProjectionRunners.runBlockFold(
        projectionContext(network, contextIndex), blocks, sink, projection);
  }

  private static ProjectionContext projectionContext(String network, QueryIndex contextIndex) {
    return contextIndex == null
        ? ProjectionContext.of(network)
        : ProjectionContext.of(network, contextIndex);
  }

  private static boolean needsPoolDatumIndex(Optional<Dex> dexFilter) {
    return dexFilter.filter(Dex.WINGRIDERS_V2::equals).isPresent();
  }

  private static void validateMode(
      String network,
      boolean cntOnly,
      boolean dexOnly,
      Optional<Dex> dexFilter,
      boolean sundaeContextTrades,
      boolean sundaeFastBackfill,
      boolean tokenMetadata,
      BlockRange blockRange,
      boolean rangeDiagnostic) {
    if (cntOnly && dexOnly) {
      throw new IllegalArgumentException("--cnt-only and --dex-only are mutually exclusive");
    }
    if (dexOnly && dexFilter.isEmpty()) {
      throw new IllegalArgumentException("--dex-only requires --dex=<DEX>");
    }
    if (dexOnly && tokenMetadata) {
      throw new IllegalArgumentException(
          "--token-metadata requires CNT output; it cannot be combined with --dex-only");
    }
    if (dexFilter.isPresent() && !dexOnly) {
      throw new IllegalArgumentException("--dex=<DEX> requires --dex-only");
    }
    if (dexFilter.filter(Dex.SUNDAESWAP_V3::equals).isPresent() && !sundaeContextTrades) {
      throw new IllegalArgumentException(
          "--dex=SUNDAESWAP_V3 requires --experimental-sundae-v3-context-trades");
    }
    validateDexFilterIsWired(network, dexFilter);
    if (sundaeFastBackfill && (!dexOnly || dexFilter.filter(Dex.SUNDAESWAP_V3::equals).isEmpty())) {
      throw new IllegalArgumentException(
          "--sundae-v3-fast-backfill requires --dex-only --dex=SUNDAESWAP_V3");
    }
    if (!blockRange.isEmpty() && !dexOnly) {
      throw new IllegalArgumentException(
          "--from-block-no/--to-block-no require --dex-only --dex=<DEX>; ranged CNT output is not"
              + " supported");
    }
    if (!blockRange.isEmpty() && !rangeDiagnostic) {
      throw new IllegalArgumentException(
          "--from-block-no/--to-block-no require explicit --range-diagnostic for unseeded"
              + " diagnostic ranges");
    }
    if (!blockRange.isEmpty() && sundaeFastBackfill) {
      throw new IllegalArgumentException(
          "--from-block-no/--to-block-no are not supported with --sundae-v3-fast-backfill");
    }
  }

  private static void validateDexFilterIsWired(String network, Optional<Dex> dexFilter) {
    if (dexFilter.isEmpty()) {
      return;
    }
    Set<Dex> wiredDexes =
        DexRegistry.forNetwork(network).defs().stream()
            .map(def -> def.dex())
            .collect(Collectors.toUnmodifiableSet());
    Dex dex = dexFilter.get();
    if (!wiredDexes.contains(dex)) {
      throw new IllegalArgumentException(
          "--dex="
              + dex.name()
              + " is not wired for cntDexExport on network "
              + network
              + "; wired DEXes: "
              + wiredDexes.stream().map(Dex::name).sorted().toList());
    }
  }

  private static Optional<Dex> dexFilter(Map<String, String> opts) {
    String value = opts.get("--dex");
    if (value == null || value.isBlank()) {
      return Optional.empty();
    }
    try {
      return Optional.of(Dex.valueOf(value.trim().toUpperCase(Locale.ROOT)));
    } catch (IllegalArgumentException e) {
      String expected = Arrays.stream(Dex.values()).map(Dex::name).toList().toString();
      throw new IllegalArgumentException(
          "unknown --dex=" + value + "; expected one of " + expected);
    }
  }

  private static long runDexBackfill(
      SettledBlockReader db, java.util.function.Consumer<IngestBlock> sink, BlockRange blockRange) {
    if (blockRange.isEmpty()) {
      return ImmutableDbBackfill.run(db, sink, MultiEraBlockDecoder.allEras(), null);
    }
    Optional<Block> tip = db.tip();
    if (tip.isEmpty()) {
      return 0;
    }
    long tipNo = tip.get().blockNumber();
    long firstNo = tipNo - db.size() + 1;
    long from = blockRange.from().orElse(firstNo);
    long to = blockRange.to().orElse(tipNo);
    if (from < firstNo || to > tipNo) {
      throw new IllegalArgumentException(
          "block range "
              + from
              + ".."
              + to
              + " is outside immutable DB range "
              + firstNo
              + ".."
              + tipNo);
    }
    long applied = 0;
    ImmutableDbBackfill.BlockDecoder decoder = MultiEraBlockDecoder.allEras();
    long n = from;
    while (true) {
      Optional<Block> sb = db.read(n);
      if (sb.isPresent()) {
        Optional<IngestBlock> block = decoder.decode(sb.orElseThrow());
        if (block.isPresent()) {
          sink.accept(block.orElseThrow());
          applied++;
        }
      }
      if (n == to) {
        break;
      }
      n = Math.addExact(n, 1);
    }
    return applied;
  }

  private record BlockRange(OptionalLong from, OptionalLong to) {
    private boolean isEmpty() {
      return from.isEmpty() && to.isEmpty();
    }
  }

  private static BlockRange blockRange(Map<String, String> opts) {
    OptionalLong from = optionalLong(opts, "--from-block-no");
    OptionalLong to = optionalLong(opts, "--to-block-no");
    if (from.isPresent() && from.getAsLong() < 0) {
      throw new IllegalArgumentException("--from-block-no must be non-negative");
    }
    if (to.isPresent() && to.getAsLong() < 0) {
      throw new IllegalArgumentException("--to-block-no must be non-negative");
    }
    if (from.isPresent() && to.isPresent() && from.getAsLong() > to.getAsLong()) {
      throw new IllegalArgumentException("--from-block-no must be <= --to-block-no");
    }
    return new BlockRange(from, to);
  }

  private static OptionalLong optionalLong(Map<String, String> opts, String key) {
    String raw = opts.get(key);
    if (raw == null || raw.isBlank()) {
      return OptionalLong.empty();
    }
    try {
      return OptionalLong.of(Long.parseLong(raw));
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(key + " must be an integer", e);
    }
  }

  private static void warnMissingCip26(Path cip26Dir, int cntRows) {
    if (cip26Dir != null || cntRows == 0) {
      return;
    }
    System.err.println(
        "[cnt-dex-export] WARNING: emitted "
            + cntRows
            + " cnt_asset rows without --cip26-dir; CIP-26 registry metadata is unavailable, "
            + "so ticker/name fields are empty and decimals default to 0 (degraded).");
  }

  private static int writeCntRowsFromOffHeap(
      String network,
      Path indexDir,
      Cip26Registry cip26,
      ProjectionSink sink,
      Map<String, String> opts)
      throws IOException {
    try (OffHeapIndex index = OffHeapIndex.openExisting(indexDir)) {
      Path configuredWorkDir = optionalPath(opts.get("--cnt-work-dir"));
      Path workDir =
          configuredWorkDir == null
              ? indexDir.resolveSibling(
                  indexDir.getFileName() + "-cnt-holders-" + ProcessHandle.current().pid())
              : configuredWorkDir;
      return writeCntRowsFromOffHeap(network, index, cip26, sink, workDir);
    }
  }

  private static int writeCntRowsFromOffHeap(
      String network, OffHeapIndex index, Cip26Registry cip26, ProjectionSink sink, Path workDir)
      throws IOException {
    return CntAssetSnapshotProjection.emitFromOffHeap(network, index, cip26, sink, workDir);
  }

  private static int writeCntRows(
      String network, QueryIndex index, Cip26Registry cip26, ProjectionSink sink) {
    return CntAssetSnapshotProjection.emitFromQueryIndex(
        ProjectionContext.of(network, index), cip26, sink);
  }

  /**
   * RocksDB-primary CNT emit (ADR-0039 §Decision point 5): co-scan the maintained {@code
   * ASSET_SUPPLY} / {@code ASSET_FIRST_MINT} / {@code ASSET_HOLDER_COUNT} projections and render
   * one {@code cnt_asset} row per positive-supply asset from the <em>precomputed</em> holder count.
   * It never routes holder counts through {@code AssetAnalytics.stats} → {@code matchesByAsset} (an
   * O(refs) rescan) and runs no sort-merge — that is the LSM fallback's job.
   */
  static int writeCntRowsFromRocksDb(
      String network, RocksDbReadView view, Cip26Registry cip26, ProjectionSink sink) {
    if (!view.holderProjectionReady()) {
      throw new IllegalStateException(
          "RocksDB index holder projection is not current (store built without"
              + " finishSettledBackfill); re-run with --off-heap-index=<dir> as the LSM fallback");
    }
    Cip26Registry registry = cip26 == null ? new Cip26Registry() : cip26;
    int[] rows = {0};
    view.forEachPositiveAsset(
        (asset, supply, holderCount, firstMintSlot) -> {
          sink.accept(
              ProjectionTableSpecs.CNT_ASSET,
              CntAssetRows.row(
                  network, asset, supply, Math.toIntExact(holderCount), firstMintSlot, registry));
          rows[0]++;
          if (rows[0] % 100_000 == 0) {
            System.out.println("[cnt-dex-export] cnt rows=" + rows[0]);
          }
        });
    return rows[0];
  }

  /**
   * Open the RocksDB read view (secondary / read-only / checkpoint) and catch it up, or {@code
   * null} if unset. In checkpoint mode {@code rocksDbIndex} is the frozen checkpoint dir opened
   * read-only ({@code catchUp} is a no-op — the tip is frozen).
   */
  private static RocksDbReadView openRocksView(
      Path rocksDbIndex, RocksDbReadView.Mode mode, Path secondaryDir) throws IOException {
    if (rocksDbIndex == null) {
      return null;
    }
    RocksDbReadView view =
        switch (mode) {
          case READ_ONLY -> RocksDbReadView.openReadOnly(rocksDbIndex);
          case CHECKPOINT -> RocksDbReadView.openCheckpoint(rocksDbIndex);
          case SECONDARY -> RocksDbReadView.openSecondary(rocksDbIndex, secondaryDir);
        };
    view.catchUp();
    return view;
  }

  private static RocksDbReadView.Mode rocksReadMode(Map<String, String> opts) {
    String raw = opts.get("--rocksdb-read-mode");
    if (raw == null || raw.isBlank() || raw.equalsIgnoreCase("secondary")) {
      return RocksDbReadView.Mode.SECONDARY;
    }
    if (raw.equalsIgnoreCase("readonly") || raw.equalsIgnoreCase("read-only")) {
      return RocksDbReadView.Mode.READ_ONLY;
    }
    if (raw.equalsIgnoreCase("checkpoint")) {
      return RocksDbReadView.Mode.CHECKPOINT;
    }
    throw new IllegalArgumentException(
        "--rocksdb-read-mode must be 'secondary', 'readonly', or 'checkpoint', got " + raw);
  }

  private static int writeMetadataRows(
      String network,
      QueryIndex index,
      Cip25RecordSource assetMetadata,
      Cip26Registry cip26,
      ProjectionSink sink) {
    return CntAssetMetadataSnapshotProjection.emitFromQueryIndex(
        ProjectionContext.of(network, index), assetMetadata, cip26, sink);
  }

  /**
   * Choose the CIP-25 source for a RocksDB-primary metadata emit (#96). When the {@code
   * ASSET_CIP25} projection is current the read view <em>is</em> the source - CIP-25 comes straight
   * from the CF and no ImmutableDB is opened (fold-free); {@code --cnt-only --token-metadata
   * --rocksdb-index} therefore needs no {@code --immutabledb}. If the CF is not current we fall
   * back to the folded spill when the DEX(+metadata) path already built one ({@code --immutabledb}
   * present), degraded; otherwise (e.g. {@code --cnt-only} against an un-backfilled store) fail
   * fast with an actionable message - mirroring the {@code holderProjectionReady} gate.
   */
  private static Cip25RecordSource selectRocksMetadataSource(
      RocksDbReadView rocksView, OnDiskCip25Records foldedSpill) {
    if (rocksView.cip25ProjectionReady()) {
      return rocksView; // fold-free: the ASSET_CIP25 CF
    }
    if (foldedSpill != null) {
      System.err.println(
          "[cnt-dex-export] WARNING: RocksDB ASSET_CIP25 projection is not current; folding the"
              + " ImmutableDB for CIP-25 (degraded - run the one-time CIP-25 backfill to make"
              + " CNT+metadata exports fold-free).");
      return foldedSpill;
    }
    throw new IllegalStateException(
        "RocksDB ASSET_CIP25 projection is not current and no ImmutableDB fold is available; run"
            + " the one-time CIP-25 backfill (Cip25BackfillMain) or pass --immutabledb to fold");
  }

  /**
   * The scratch directory for the CIP-25 metadata spill: {@code --cnt-metadata-work-dir} when set,
   * else a sibling of the off-heap index (or the ImmutableDB) on the same big disk, else the temp
   * dir. It is created + removed by {@link OnDiskCip25Records}, scoped to this export run.
   */
  private static Path metadataWorkDir(
      Map<String, String> opts, Path offHeapIndex, Path immutableDb) {
    Path configured = optionalPath(opts.get("--cnt-metadata-work-dir"));
    if (configured != null) {
      return configured;
    }
    String suffix = "cnt-cip25-metadata-" + ProcessHandle.current().pid();
    Path base = offHeapIndex != null ? offHeapIndex : immutableDb;
    if (base != null) {
      return base.resolveSibling(base.getFileName() + "-" + suffix);
    }
    return Path.of(System.getProperty("java.io.tmpdir"), suffix);
  }

  private static int writeMetadataRowsFromOffHeap(
      String network,
      Path offHeapIndex,
      Cip25RecordSource assetMetadata,
      Cip26Registry cip26,
      ProjectionSink sink)
      throws IOException {
    try (OffHeapIndex index = OffHeapIndex.openExisting(offHeapIndex)) {
      return CntAssetMetadataSnapshotProjection.emitFromOffHeap(
          network, index, assetMetadata, cip26, sink);
    }
  }

  private static JsonEachRowSinks.RowSink sink(Map<String, String> opts) {
    String outDir = opts.get("--out-dir");
    String clickhouse = opts.get("--clickhouse");
    if (outDir == null && clickhouse == null) {
      throw new IllegalArgumentException("set --out-dir=<dir> or --clickhouse=<url>");
    }
    if (outDir != null && clickhouse != null) {
      throw new IllegalArgumentException("set only one of --out-dir or --clickhouse");
    }
    if (outDir != null) {
      return new JsonEachRowSinks.DirectorySink(Path.of(outDir));
    }
    if (!opts.containsKey("--clickhouse-append")) {
      throw new IllegalArgumentException(
          "--clickhouse appends rows; pass --clickhouse-append to acknowledge replay semantics");
    }
    return new JsonEachRowSinks.ClickHouseSink(
        clickhouse,
        opts.getOrDefault("--clickhouse-db", "sentry"),
        opts.getOrDefault("--clickhouse-user", ""),
        opts.getOrDefault("--clickhouse-password", ""));
  }

  private static Cip26Registry cip26(Path dir) throws IOException {
    Cip26Registry registry = new Cip26Registry();
    if (dir == null) {
      return registry;
    }
    try (var files = Files.walk(dir)) {
      for (Path p : files.filter(Files::isRegularFile).toList()) {
        registry.add(Files.readString(p));
      }
    }
    return registry;
  }

  private static Path optionalPath(String path) {
    return path == null || path.isBlank() ? null : Path.of(path);
  }

  private static String required(Map<String, String> opts, String key) {
    String value = opts.get(key);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("missing " + key);
    }
    return value;
  }

  private static Map<String, String> parse(String[] args) {
    Map<String, String> opts = new HashMap<>();
    for (String arg : args) {
      if (!arg.startsWith("--")) {
        throw new IllegalArgumentException("expected --key=value or --flag, got " + arg);
      }
      int eq = arg.indexOf('=');
      if (eq < 0) {
        opts.put(arg, "true");
      } else {
        opts.put(arg.substring(0, eq), arg.substring(eq + 1));
      }
    }
    return opts;
  }
}
