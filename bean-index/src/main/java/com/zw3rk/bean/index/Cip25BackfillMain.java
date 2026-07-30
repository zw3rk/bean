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

import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.MultiEraBlockDecoder;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * One-time backfill of the maintained {@code ASSET_CIP25} column family (#96) for an
 * <b>existing</b> RocksDB index that was <em>not</em> built from genesis with CIP-25 capture - the
 * escape hatch that avoids a full 46 GB index rebuild (PRD §7-B). It opens the RocksDB index
 * <b>read-write</b> (so it must run as a maintenance step on the primary, never concurrently with
 * live follow) and the ImmutableDB <b>read-only</b>, folds the settled range once through the
 * <em>same</em> {@link AssetMetadataProjection#forEachMintedCip25} extractor the export oracle uses
 * (via {@link RocksDbIndex#backfillCip25}), then stamps the projection {@code current}. Idempotent:
 * re-running only overwrites CF values last-write-wins and re-stamps the marker.
 *
 * <p>One fold = about one export fold (~2h on mainnet), paid <b>once</b>; thereafter every
 * CNT+metadata export is fold-free. It writes only the {@code ASSET_CIP25} CF + a marker - it does
 * not touch the 46 GB {@code matches} data - so it is cheaper than a from-genesis rebuild.
 *
 * <pre>{@code
 * cip25Backfill --rocksdb-index <dir> --immutabledb <dir>
 * }</pre>
 */
public final class Cip25BackfillMain {

  private Cip25BackfillMain() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> opts = parse(args);
    Path rocksDir = required(opts, "--rocksdb-index");
    Path immutableDir = required(opts, "--immutabledb");

    long start = System.nanoTime();
    try (RocksDbIndex rocks = RocksDbIndex.open(rocksDir);
        SettledBlockReader db = SettledBlockReader.open(immutableDir)) {
      rocks.markCip25ProjectionRebuildingPublic();
      long applied =
          ImmutableDbBackfill.run(db, rocks::backfillCip25, MultiEraBlockDecoder.allEras(), null);
      rocks.markCip25ProjectionCurrent();
      double seconds = (System.nanoTime() - start) / 1_000_000_000.0;
      System.out.printf(
          "[cip25-backfill] rocksdb=%s immutabledb=%s blocks=%d seconds=%.1f -> ASSET_CIP25"
              + " current%n",
          rocksDir, immutableDir, applied, seconds);
    }
  }

  // ---- tiny arg parsing (mirrors CntDexExportMain) ---------------------------------------------

  private static Map<String, String> parse(String[] args) {
    Map<String, String> opts = new HashMap<>();
    for (String arg : args) {
      int eq = arg.indexOf('=');
      if (eq >= 0) {
        opts.put(arg.substring(0, eq), arg.substring(eq + 1));
      } else {
        opts.put(arg, "");
      }
    }
    return opts;
  }

  private static Path required(Map<String, String> opts, String key) {
    String value = opts.get(key);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("missing " + key + "=<dir>");
    }
    return Path.of(value);
  }
}
