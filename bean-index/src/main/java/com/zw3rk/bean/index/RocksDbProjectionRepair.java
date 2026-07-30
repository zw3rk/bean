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
import com.zw3rk.bean.index.cnt.AdaHandle;
import com.zw3rk.bean.index.dex.DexPoolTracker;
import com.zw3rk.bean.index.dex.DexRegistry;
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.MultiEraBlockDecoder;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import com.zw3rk.bean.storage.api.SettledBlockReader.Block;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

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

    String immutableDb =
        requireImmutableDb(
            opts,
            "RocksDB projection manifest tip "
                + manifestTip
                + " is behind index tip "
                + indexTip
                + " but --immutabledb is not available for projection replay");
    ProjectionFolders folders = projectionFolders(opts, index, network);
    folders.restore(bundle);

    long started = System.nanoTime();
    long applied;
    try (SettledBlockReader db = SettledBlockReader.open(Path.of(immutableDb))) {
      applied = ImmutableDbBackfill.runUntil(db, folders::apply, decoder, manifestTip, indexTip);
    } catch (SettledBlockReader.InvalidStoreRootException e) {
      throw new IllegalStateException(
          "cannot replay stale RocksDB projection bundle from "
              + manifestTip
              + " to "
              + indexTip
              + ": configured ImmutableDB root is invalid: "
              + immutableDb,
          e);
    }

    ProjectionBundleStore.Bundle repaired = folders.snapshot();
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
        "[bean-index] repaired RocksDB projection bundle from %s to %s; applied=%d;"
            + " elapsedMs=%.1f%n",
        manifestTip,
        indexTip,
        applied,
        (System.nanoTime() - started) / 1_000_000.0);
    return new ProjectionSeed(true, snapshots, Optional.of(repaired));
  }

  public static ProjectionSeed rebuildBundleToTip(
      Map<String, String> opts,
      Path rocksDbDir,
      QueryIndex index,
      String network,
      IndexPoint indexTip)
      throws IOException {
    return rebuildBundleToTip(
        opts, rocksDbDir, index, network, indexTip, MultiEraBlockDecoder.allEras());
  }

  static ProjectionSeed rebuildBundleToTip(
      Map<String, String> opts,
      Path rocksDbDir,
      QueryIndex index,
      String network,
      IndexPoint indexTip,
      ImmutableDbBackfill.BlockDecoder decoder)
      throws IOException {
    Objects.requireNonNull(opts, "opts");
    Objects.requireNonNull(rocksDbDir, "rocksDbDir");
    Objects.requireNonNull(index, "index");
    Objects.requireNonNull(decoder, "decoder");
    if (indexTip == null) {
      ProjectionBundleStore.Bundle empty = emptyBundleAt(null);
      RocksDbBackendFactory.clearProjectionBundle(rocksDbDir);
      return new ProjectionSeed(true, List.of(), Optional.of(empty));
    }
    String immutableDb =
        requireImmutableDb(
            opts,
            "cannot rebuild RocksDB projection bundle to "
                + indexTip
                + ": --immutabledb is not available");
    ProjectionFolders folders = projectionFolders(opts, index, network);
    long started = System.nanoTime();
    long applied;
    try (SettledBlockReader db = SettledBlockReader.open(Path.of(immutableDb))) {
      requireOriginRetained(db, indexTip);
      applied = ImmutableDbBackfill.runUntil(db, folders::apply, decoder, null, indexTip);
    }
    ProjectionBundleStore.Bundle rebuilt = folders.snapshot();
    if (!indexTip.equals(rebuilt.tip())) {
      throw new IllegalStateException(
          "RocksDB projection rebuild ended at "
              + rebuilt.tip()
              + " instead of index tip "
              + indexTip);
    }
    List<ProjectionSnapshot> snapshots =
        RocksDbBackendFactory.writeProjectionBundle(
            rocksDbDir, network, immutableDb, indexTip, rebuilt);
    System.out.printf(
        java.util.Locale.ROOT,
        "[bean-index] rebuilt RocksDB projection bundle from retained origin to %s; applied=%d;"
            + " elapsedMs=%.1f%n",
        indexTip,
        applied,
        (System.nanoTime() - started) / 1_000_000.0);
    return new ProjectionSeed(true, snapshots, Optional.of(rebuilt));
  }

  private static String requireImmutableDb(Map<String, String> opts, String message) {
    String immutableDb = opts.get("--immutabledb");
    if (immutableDb == null || immutableDb.isBlank()) {
      throw new IllegalStateException(message);
    }
    return immutableDb;
  }

  private static void requireOriginRetained(SettledBlockReader db, IndexPoint indexTip) {
    Block first =
        db.first()
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "cannot rebuild RocksDB projection bundle to "
                            + indexTip
                            + ": ImmutableDB is empty"));
    if (first.blockNumber() != 0) {
      throw new IllegalStateException(
          "cannot rebuild RocksDB projection bundle to "
              + indexTip
              + ": retained ImmutableDB starts at block "
              + first.blockNumber()
              + " instead of origin block 0");
    }
  }

  static ProjectionBundleStore.Bundle emptyBundleAt(IndexPoint tip) {
    return new ProjectionBundleStore.Bundle(
        new HandleIndex.Snapshot(AdaHandle.allPolicies(), tip, Map.of()),
        new DexPoolTracker.Snapshot(tip, Map.of()),
        new DexTradeTracker.Snapshot(tip, Map.of(), Map.of(), Map.of()),
        new LedgerProjection.Snapshot(
            tip,
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Set.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            GovState.EMPTY));
  }

  private static ProjectionFolders projectionFolders(
      Map<String, String> opts, QueryIndex index, String network) {
    DexRegistry dexRegistry = DexRegistry.forNetwork(network);
    return new ProjectionFolders(
        new HandleIndex(),
        new DexPoolTracker(dexRegistry, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH, index),
        new DexTradeTracker(
            dexRegistry,
            InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH,
            index,
            BeanIndexMain.contextTradeDecoders(opts)),
        new LedgerProjection());
  }

  private record ProjectionFolders(
      HandleIndex handles,
      DexPoolTracker dexPools,
      DexTradeTracker dexTrades,
      LedgerProjection ledger) {

    void restore(ProjectionBundleStore.Bundle bundle) {
      handles.restore(bundle.handles());
      dexPools.restore(bundle.dexPools());
      dexTrades.restore(bundle.dexTrades());
      ledger.restore(bundle.ledger());
    }

    void apply(IngestBlock block) {
      handles.apply(block);
      dexPools.apply(block);
      dexTrades.apply(block);
      ledger.apply(block);
    }

    ProjectionBundleStore.Bundle snapshot() {
      return new ProjectionBundleStore.Bundle(
          handles.snapshot(), dexPools.snapshot(), dexTrades.snapshot(), ledger.snapshot());
    }
  }
}
