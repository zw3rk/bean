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

import com.zw3rk.bean.index.analytics.JsonEachRowSinks;
import com.zw3rk.bean.index.cnt.Cip26Registry;
import com.zw3rk.bean.index.cnt.CntAssetRows;
import com.zw3rk.bean.index.dex.Dex;
import com.zw3rk.bean.index.dex.DexCntEnricher;
import com.zw3rk.bean.index.dex.DexRegistry;
import com.zw3rk.bean.index.dex.DexTransactionContextOrderBookFillDecoder;
import com.zw3rk.bean.index.dex.DexTransactionContextOrderBookFillDecoders;
import com.zw3rk.bean.index.dex.DexTransactionContextTradeDecoder;
import com.zw3rk.bean.index.dex.DexTransactionContextTradeDecoders;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.MultiEraBlockDecoder;
import com.zw3rk.bean.index.projection.ProjectionSink;
import com.zw3rk.bean.index.projection.ProjectionTableSpecs;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import com.zw3rk.bean.storage.LsmSortedStore;
import com.zw3rk.bean.storage.MergePolicy;
import com.zw3rk.bean.storage.SortedRun;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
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
    BlockRange blockRange = blockRange(opts);
    boolean rangeDiagnostic = opts.containsKey("--range-diagnostic");
    validateMode(
        network,
        cntOnly,
        dexOnly,
        dexFilter,
        sundaeContextTrades,
        sundaeFastBackfill,
        blockRange,
        rangeDiagnostic);

    Path immutableDb = optionalPath(opts.get("--immutabledb"));
    if (!cntOnly && immutableDb == null) {
      throw new IllegalArgumentException("missing --immutabledb");
    }
    Path cip26Dir = optionalPath(opts.get("--cip26-dir"));
    Cip26Registry cip26 = dexOnly ? new Cip26Registry() : cip26(cip26Dir);
    Path offHeapIndex = optionalPath(opts.get("--off-heap-index"));
    if (dexOnly
        && dexFilter.filter(Dex.WINGRIDERS_V2::equals).isPresent()
        && offHeapIndex == null) {
      throw new IllegalArgumentException(
          "--dex=WINGRIDERS_V2 requires --off-heap-index=<dir> to resolve datum-hash pool outputs");
    }
    List<DexTransactionContextTradeDecoder> contextTradeDecoders =
        sundaeContextTrades
            ? DexTransactionContextTradeDecoders.sundaeSwapV3()
            : DexTransactionContextTradeDecoders.none();
    List<DexTransactionContextOrderBookFillDecoder> contextOrderBookFillDecoders =
        DexTransactionContextOrderBookFillDecoders.none();

    try (JsonEachRowSinks.RowSink rowSink = sink(opts)) {
      ProjectionSink projectionSink = ProjectionSink.rowSink(rowSink);
      InMemoryIndex memoryIndex = null;
      long applied = 0;
      if (!cntOnly) {
        if (sundaeFastBackfill) {
          if (offHeapIndex == null) {
            throw new IllegalArgumentException(
                "--sundae-v3-fast-backfill requires --off-heap-index=<dir>");
          }
          try (ImmutableDb db = new ImmutableDb(immutableDb);
              OffHeapIndex index = OffHeapIndex.openExisting(offHeapIndex)) {
            SundaeV3FastBackfill.BlockLookup blocks =
                new SundaeV3FastBackfill.BlockLookup() {
                  @Override
                  public Optional<IngestBlock> block(long blockNo) {
                    return db.atNumber(blockNo).flatMap(MultiEraBlockDecoder.allEras()::decode);
                  }

                  @Override
                  public OptionalLong blockNo(IndexPoint point) {
                    return db.blockNo(point.hash());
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
          try (ImmutableDb db = new ImmutableDb(immutableDb);
              OffHeapIndex contextOffHeap =
                  (offHeapIndex != null && (sundaeContextTrades || needsPoolDatumIndex(dexFilter)))
                      ? OffHeapIndex.openExisting(offHeapIndex)
                      : null) {
            boolean hasContextDecoders =
                !contextTradeDecoders.isEmpty() || !contextOrderBookFillDecoders.isEmpty();
            InMemoryIndex replayMemoryIndex =
                offHeapIndex == null
                        && (!dexOnly || hasContextDecoders || needsPoolDatumIndex(dexFilter))
                    ? new InMemoryIndex()
                    : null;
            memoryIndex = replayMemoryIndex;
            QueryIndex contextIndex = contextOffHeap != null ? contextOffHeap : replayMemoryIndex;
            DexCntEnricher dex =
                new DexCntEnricher(
                    DexRegistry.forNetwork(network),
                    contextIndex,
                    contextTradeDecoders,
                    contextOrderBookFillDecoders);
            applied =
                runDexBackfill(
                    db,
                    block -> {
                      if (replayMemoryIndex != null) {
                        replayMemoryIndex.apply(block);
                      }
                      writeDexRows(network, dex, block, projectionSink, dexFilter);
                    },
                    blockRange);
            if (rangeDiagnostic) {
              writeRangeDiagnosticSummary(opts, blockRange, dexFilter.orElseThrow(), applied);
            }
          }
        }
      } else if (offHeapIndex == null) {
        throw new IllegalArgumentException("--cnt-only requires --off-heap-index=<dir>");
      }

      int cntRows = 0;
      if (!dexOnly) {
        cntRows =
            offHeapIndex == null
                ? writeCntRows(network, memoryIndex, cip26, projectionSink)
                : writeCntRowsFromOffHeap(network, offHeapIndex, cip26, projectionSink, opts);
        warnMissingCip26(cip26Dir, cntRows);
      }
      System.out.println(
          "[cnt-dex-export] network="
              + network
              + dexFilter.map(d -> " dex=" + d.name()).orElse("")
              + " blocks="
              + applied
              + " cnt_asset_rows="
              + cntRows);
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
    DexCntEnricher dex =
        new DexCntEnricher(
            registry, contextIndex, contextTradeDecoders, contextOrderBookFillDecoders);
    long applied = 0;
    for (IngestBlock block : blocks) {
      writeDexRows(network, dex, block, sink, dexFilter);
      applied++;
    }
    return applied;
  }

  private static void writeDexRows(
      String network,
      DexCntEnricher dex,
      IngestBlock block,
      ProjectionSink sink,
      Optional<Dex> dexFilter) {
    DexCntEnricher.BlockDexRows rows = dex.enrich(block);
    rows.pools().stream()
        .filter(p -> matchesDexFilter(p.dex(), dexFilter))
        .forEach(
            p ->
                sink.accept(
                    ProjectionTableSpecs.DEX_POOL_STATE,
                    DexCntEnricher.poolStateRow(network, p)));
    rows.swaps().stream()
        .filter(s -> matchesDexFilter(s.dex(), dexFilter))
        .forEach(
            s -> sink.accept(ProjectionTableSpecs.DEX_SWAP, DexCntEnricher.swapRow(network, s)));
    rows.orderBookFills().stream()
        .filter(f -> matchesDexFilter(f.dex(), dexFilter))
        .forEach(
            f ->
                sink.accept(
                    ProjectionTableSpecs.DEX_ORDERBOOK_FILL,
                    DexCntEnricher.orderBookFillRow(network, f)));
  }

  private static boolean matchesDexFilter(Dex dex, Optional<Dex> dexFilter) {
    return dexFilter.isEmpty() || dexFilter.get() == dex;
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
      BlockRange blockRange,
      boolean rangeDiagnostic) {
    if (cntOnly && dexOnly) {
      throw new IllegalArgumentException("--cnt-only and --dex-only are mutually exclusive");
    }
    if (dexOnly && dexFilter.isEmpty()) {
      throw new IllegalArgumentException("--dex-only requires --dex=<DEX>");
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
          "--from-block-no/--to-block-no require --dex-only --dex=<DEX>; ranged CNT output is not supported");
    }
    if (!blockRange.isEmpty() && !rangeDiagnostic) {
      throw new IllegalArgumentException(
          "--from-block-no/--to-block-no require explicit --range-diagnostic for unseeded diagnostic ranges");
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
      ImmutableDb db, java.util.function.Consumer<IngestBlock> sink, BlockRange blockRange) {
    if (blockRange.isEmpty()) {
      return ImmutableDbBackfill.run(db, sink, MultiEraBlockDecoder.allEras(), null);
    }
    Optional<StoredBlock> tip = db.tip();
    if (tip.isEmpty()) {
      return 0;
    }
    long tipNo = tip.get().blockNo();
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
    for (long n = from; n <= to; n++) {
      Optional<StoredBlock> sb = db.atNumber(n);
      if (sb.isEmpty()) {
        continue;
      }
      Optional<IngestBlock> block = decoder.decode(sb.get());
      if (block.isPresent()) {
        sink.accept(block.get());
        applied++;
      }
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

  private record AssetSeed(BigInteger supply, OptionalLong firstMintSlot) {}

  private static int writeCntRowsFromOffHeap(
      String network,
      OffHeapIndex index,
      Cip26Registry cip26,
      ProjectionSink sink,
      Path workDir)
      throws IOException {
    Map<AssetId, AssetSeed> assets = positiveAssets(index);
    System.out.println("[cnt-dex-export] cnt positive_assets=" + assets.size());
    Map<AssetId, Integer> holderCounts = holderCounts(index, assets.keySet(), workDir);
    int rows = 0;
    for (Map.Entry<AssetId, AssetSeed> e : assets.entrySet()) {
      AssetSeed seed = e.getValue();
      sink.accept(
          ProjectionTableSpecs.CNT_ASSET,
          CntAssetRows.row(
              network,
              e.getKey(),
              seed.supply(),
              holderCounts.getOrDefault(e.getKey(), 0),
              seed.firstMintSlot(),
              cip26));
      rows++;
      if (rows % 100_000 == 0) {
        System.out.println("[cnt-dex-export] cnt rows=" + rows + "/" + assets.size());
      }
    }
    return rows;
  }

  private static Map<AssetId, AssetSeed> positiveAssets(OffHeapIndex index) {
    Map<AssetId, AssetSeed> out = new LinkedHashMap<>();
    index.forEachAssetSupply(
        (key, value) -> {
          AssetId asset = IndexCodecs.assetIdFromKey(key);
          BigInteger supply = new BigInteger(value);
          if (supply.signum() > 0) {
            out.put(asset, new AssetSeed(supply, index.assetFirstMintSlot(asset)));
          }
        });
    return out;
  }

  private static Map<AssetId, Integer> holderCounts(
      OffHeapIndex index, Set<AssetId> positiveAssets, Path workDir) throws IOException {
    deleteRecursively(workDir);
    long flushBudget = 128L << 20;
    int bloomBits = 10;
    try (LsmSortedStore holders =
        LsmSortedStore.create(
            workDir, "cntHolders", new MergePolicy.KeepFirst(), flushBudget, bloomBits)) {
      long liveMatches = 0;
      long assetAddressPairs = 0;
      Iterator<SortedRun.Entry> matches = index.matchEntries();
      Iterator<SortedRun.Entry> spent = index.spentEntries();
      SortedRun.Entry spentHead = next(spent);
      while (matches.hasNext()) {
        SortedRun.Entry matchEntry = matches.next();
        byte[] refKey = matchEntry.key();
        while (spentHead != null && Arrays.compareUnsigned(spentHead.key(), refKey) < 0) {
          spentHead = next(spent);
        }
        if (spentHead != null && Arrays.equals(spentHead.key(), refKey)) {
          continue;
        }
        Match match = MatchCodec.decode(matchEntry.value());
        if (!match.assets().quantities().isEmpty()) {
          byte[] address = match.address();
          for (Map.Entry<AssetId, BigInteger> e : match.assets().quantities().entrySet()) {
            if (e.getValue().signum() > 0 && positiveAssets.contains(e.getKey())) {
              holders.put(holderKey(e.getKey(), address), EMPTY);
              assetAddressPairs++;
            }
          }
        }
        liveMatches++;
        if (liveMatches % 1_000_000 == 0) {
          System.out.println(
              "[cnt-dex-export] cnt live_matches="
                  + liveMatches
                  + " asset_address_pairs="
                  + assetAddressPairs);
        }
      }
      System.out.println(
          "[cnt-dex-export] cnt compact holder pairs="
              + assetAddressPairs
              + " work_dir="
              + workDir);
      holders.compact();
      Map<AssetId, Integer> counts = countHolders(holders);
      System.out.println("[cnt-dex-export] cnt holder_count_assets=" + counts.size());
      return counts;
    } finally {
      deleteRecursively(workDir);
    }
  }

  private static SortedRun.Entry next(Iterator<SortedRun.Entry> it) {
    return it.hasNext() ? it.next() : null;
  }

  private static final byte[] EMPTY = new byte[0];

  private static byte[] holderKey(AssetId asset, byte[] address) {
    byte[] assetKey = IndexCodecs.assetKey(asset);
    if (assetKey.length > 255) {
      throw new IllegalArgumentException("asset key too long: " + assetKey.length);
    }
    byte[] key = new byte[1 + assetKey.length + address.length];
    key[0] = (byte) assetKey.length;
    System.arraycopy(assetKey, 0, key, 1, assetKey.length);
    System.arraycopy(address, 0, key, 1 + assetKey.length, address.length);
    return key;
  }

  private static byte[] holderAssetKey(byte[] holderKey) {
    int assetKeyLength = holderKey[0] & 0xff;
    return Arrays.copyOfRange(holderKey, 1, 1 + assetKeyLength);
  }

  private static Map<AssetId, Integer> countHolders(LsmSortedStore holders) {
    Map<AssetId, Integer> counts = new HashMap<>();
    class Counter {
      byte[] key;
      int count;

      void accept(byte[] nextKey) {
        if (key == null) {
          key = nextKey;
          count = 0;
          return;
        }
        if (!Arrays.equals(key, nextKey)) {
          flush();
          key = nextKey;
          count = 0;
        }
      }

      void flush() {
        if (key != null) {
          counts.put(IndexCodecs.assetIdFromKey(key), count);
        }
      }
    }
    Counter counter = new Counter();
    holders.forEach(
        (key, ignored) -> {
          counter.accept(holderAssetKey(key));
          counter.count++;
        });
    counter.flush();
    return counts;
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var paths = Files.walk(root)) {
      for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static int writeCntRows(
      String network, QueryIndex index, Cip26Registry cip26, ProjectionSink sink) {
    int cntRows = 0;
    for (AssetId asset : index.mintedAssets()) {
      if (index.assetSupply(asset).compareTo(BigInteger.ZERO) > 0) {
        sink.accept(ProjectionTableSpecs.CNT_ASSET, CntAssetRows.row(network, index, asset, cip26));
        cntRows++;
      }
    }
    return cntRows;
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
