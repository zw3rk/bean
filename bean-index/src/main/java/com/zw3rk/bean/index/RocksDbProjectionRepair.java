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

import com.zw3rk.bean.index.backend.ProjectionBundleStore;
import com.zw3rk.bean.index.backend.ProjectionSeed;
import com.zw3rk.bean.index.backend.ProjectionSnapshot;
import com.zw3rk.bean.index.backend.RocksDbBackendFactory;
import com.zw3rk.bean.index.dex.DexPoolTracker;
import com.zw3rk.bean.index.dex.DexRegistry;
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.MultiEraBlockDecoder;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Projection-only RocksDB sidecar repair from a retained ImmutableDB tail. */
public final class RocksDbProjectionRepair {

  private RocksDbProjectionRepair() {}

  public static ProjectionSeed repairStaleBundle(
      Map<String, String> opts,
      Path rocksDbDir,
      RocksDbIndex index,
      String network,
      ProjectionBundleStore.Bundle bundle,
      IndexPoint manifestTip,
      IndexPoint indexTip)
      throws IOException {
    ImmutableDbBackfill.BlockDecoder decoder =
        opts.containsKey("--from-genesis")
            ? MultiEraBlockDecoder.allEras()
            : ImmutableDbBackfill.conway();
    return repairStaleBundle(
        opts, rocksDbDir, index, network, bundle, manifestTip, indexTip, decoder);
  }

  static ProjectionSeed repairStaleBundle(
      Map<String, String> opts,
      Path rocksDbDir,
      QueryIndex index,
      String network,
      ProjectionBundleStore.Bundle bundle,
      IndexPoint manifestTip,
      IndexPoint indexTip,
      ImmutableDbBackfill.BlockDecoder decoder)
      throws IOException {
    Objects.requireNonNull(opts, "opts");
    Objects.requireNonNull(rocksDbDir, "rocksDbDir");
    Objects.requireNonNull(index, "index");
    Objects.requireNonNull(bundle, "bundle");
    Objects.requireNonNull(manifestTip, "manifestTip");
    Objects.requireNonNull(indexTip, "indexTip");
    Objects.requireNonNull(decoder, "decoder");

    String immutableDb = opts.get("--immutabledb");
    if (immutableDb == null || immutableDb.isBlank()) {
      throw new IllegalStateException(
          "RocksDB projection manifest tip "
              + manifestTip
              + " is behind index tip "
              + indexTip
              + " but --immutabledb is not available for projection replay");
    }

    HandleIndex handleIndex = new HandleIndex();
    handleIndex.restore(bundle.handles());

    DexRegistry dexRegistry = DexRegistry.forNetwork(network);
    DexPoolTracker dexPools =
        new DexPoolTracker(dexRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH, index);
    DexTradeTracker dexTrades =
        new DexTradeTracker(
            dexRegistry,
            InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH,
            index,
            BeanIndexMain.contextTradeDecoders(opts));
    dexPools.restore(bundle.dexPools());
    dexTrades.restore(bundle.dexTrades());

    LedgerProjection ledgerProjection = new LedgerProjection();
    ledgerProjection.restore(bundle.ledger());

    long started = System.nanoTime();
    long applied;
    try (ImmutableDb db = new ImmutableDb(Path.of(immutableDb))) {
      applied =
          ImmutableDbBackfill.runUntil(
              db,
              block -> {
                handleIndex.apply(block);
                dexPools.apply(block);
                dexTrades.apply(block);
                ledgerProjection.apply(block);
              },
              decoder,
              manifestTip,
              indexTip);
    }

    ProjectionBundleStore.Bundle repaired =
        new ProjectionBundleStore.Bundle(
            handleIndex.snapshot(),
            dexPools.snapshot(),
            dexTrades.snapshot(),
            ledgerProjection.snapshot());
    if (!indexTip.equals(repaired.tip())) {
      throw new IllegalStateException(
          "RocksDB projection repair ended at "
              + repaired.tip()
              + " instead of index tip "
              + indexTip);
    }
    List<ProjectionSnapshot> snapshots =
        RocksDbBackendFactory.writeProjectionBundle(
            rocksDbDir, network, immutableDb, indexTip, repaired);
    System.out.printf(
        java.util.Locale.ROOT,
        "[bean-index] repaired RocksDB projection bundle from %s to %s; applied=%d; elapsedMs=%.1f%n",
        manifestTip,
        indexTip,
        applied,
        (System.nanoTime() - started) / 1_000_000.0);
    return new ProjectionSeed(true, snapshots, Optional.of(repaired));
  }
}
