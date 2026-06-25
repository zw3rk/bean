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
import com.zw3rk.bean.index.dex.DexCntEnricher;
import com.zw3rk.bean.index.dex.DexRegistry;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.MultiEraBlockDecoder;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/** Settled-chain CNT/DEX exporter for the Kalxas ClickHouse cache. */
public final class CntDexExportMain {

  private CntDexExportMain() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> opts = parse(args);
    String network = required(opts, "--network");
    Path immutableDb = Path.of(required(opts, "--immutabledb"));
    Cip26Registry cip26 = cip26(opts.get("--cip26-dir"));
    Path offHeapIndex = optionalPath(opts.get("--off-heap-index"));

    try (ImmutableDb db = new ImmutableDb(immutableDb);
        JsonEachRowSinks.RowSink sink = sink(opts)) {
      InMemoryIndex memoryIndex = offHeapIndex == null ? new InMemoryIndex() : null;
      DexCntEnricher dex = new DexCntEnricher(DexRegistry.forNetwork(network));
      long applied =
          ImmutableDbBackfill.run(
              db,
              block -> {
                if (memoryIndex != null) {
                  memoryIndex.apply(block);
                }
                DexCntEnricher.BlockDexRows rows = dex.enrich(block);
                rows.pools()
                    .forEach(
                        p ->
                            sink.accept("dex_pool_state", DexCntEnricher.poolStateRow(network, p)));
                rows.swaps()
                    .forEach(s -> sink.accept("dex_swap", DexCntEnricher.swapRow(network, s)));
              },
              MultiEraBlockDecoder.allEras(),
              null);

      int cntRows =
          offHeapIndex == null
              ? writeCntRows(network, memoryIndex, cip26, sink)
              : writeCntRowsFromOffHeap(network, offHeapIndex, cip26, sink);
      System.out.println(
          "[cnt-dex-export] network="
              + network
              + " blocks="
              + applied
              + " cnt_asset_rows="
              + cntRows);
    }
  }

  private static int writeCntRowsFromOffHeap(
      String network, Path indexDir, Cip26Registry cip26, JsonEachRowSinks.RowSink sink)
      throws IOException {
    try (OffHeapIndex index = OffHeapIndex.openExisting(indexDir)) {
      return writeCntRows(network, index, cip26, sink);
    }
  }

  private static int writeCntRows(
      String network, QueryIndex index, Cip26Registry cip26, JsonEachRowSinks.RowSink sink) {
    int cntRows = 0;
    for (AssetId asset : index.mintedAssets()) {
      if (index.assetSupply(asset).compareTo(BigInteger.ZERO) > 0) {
        sink.accept("cnt_asset", CntAssetRows.row(network, index, asset, cip26));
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

  private static Cip26Registry cip26(String dir) throws IOException {
    Cip26Registry registry = new Cip26Registry();
    if (dir == null) {
      return registry;
    }
    try (var files = Files.walk(Path.of(dir))) {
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
