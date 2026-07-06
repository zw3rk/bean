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

import com.zw3rk.bean.index.cnt.Cip26Entry;
import com.zw3rk.bean.index.cnt.Cip26Registry;
import com.zw3rk.bean.index.cnt.Cip67;
import com.zw3rk.bean.index.cnt.CntAssetMetadataRows;
import com.zw3rk.bean.index.cnt.OffChainTokenMetadata;
import com.zw3rk.bean.index.cnt.OffChainTokenMetadataSource;
import com.zw3rk.bean.index.cnt.TokenMetadataResolver;
import com.zw3rk.bean.index.projection.ProjectionContext;
import com.zw3rk.bean.index.projection.ProjectionSink;
import com.zw3rk.bean.index.projection.ProjectionTableSpecs;
import com.zw3rk.bean.index.projection.SnapshotProjection;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/** Snapshot projection for source-bearing CNT metadata in {@code sentry.cnt_asset_metadata}. */
public final class CntAssetMetadataSnapshotProjection implements SnapshotProjection {

  private final Cip25RecordSource assetMetadata;
  private final OffChainTokenMetadataSource offChain;

  public CntAssetMetadataSnapshotProjection(
      Cip25RecordSource assetMetadata, OffChainTokenMetadataSource offChain) {
    this.assetMetadata = assetMetadata;
    this.offChain = offChain == null ? OffChainTokenMetadataSource.NONE : offChain;
  }

  @Override
  public void emit(ProjectionContext context, ProjectionSink sink) {
    emitFromQueryIndex(context, assetMetadata, offChain, sink);
  }

  public static int emitFromQueryIndex(
      ProjectionContext context,
      Cip25RecordSource assetMetadata,
      Cip26Registry cip26,
      ProjectionSink sink) {
    return emitFromQueryIndex(context, assetMetadata, cip26Source(cip26), sink);
  }

  public static int emitFromQueryIndex(
      ProjectionContext context,
      Cip25RecordSource assetMetadata,
      OffChainTokenMetadataSource offChain,
      ProjectionSink sink) {
    Objects.requireNonNull(context, "context");
    Objects.requireNonNull(sink, "sink");
    QueryIndex index =
        context
            .index()
            .orElseThrow(
                () -> new IllegalArgumentException("CNT metadata projection requires QueryIndex"));
    OffChainTokenMetadataSource source =
        offChain == null ? OffChainTokenMetadataSource.NONE : offChain;
    return index.read(() -> emitRows(context.network(), index, assetMetadata, source, sink));
  }

  public static int emitFromOffHeap(
      String network,
      OffHeapIndex index,
      Cip25RecordSource assetMetadata,
      Cip26Registry cip26,
      ProjectionSink sink) {
    Objects.requireNonNull(network, "network");
    Objects.requireNonNull(index, "index");
    Objects.requireNonNull(sink, "sink");
    return emitRowsFast(network, index, assetMetadata, cip26Source(cip26), sink);
  }

  // ---------------------------------------------------------------------------------------------
  // Reference sequential path (small / in-memory indexes; the correctness reference for the fast
  // off-heap path). Iterates every minted asset and resolves per-asset — fine when matchesByAsset
  // is an on-heap lookup, but O(assets) random reads into a hundreds-of-GB off-heap index when it
  // is not, which is why emitFromOffHeap uses the gated + parallel path below.
  // ---------------------------------------------------------------------------------------------

  private static int emitRows(
      String network,
      QueryIndex index,
      Cip25RecordSource assetMetadata,
      OffChainTokenMetadataSource offChain,
      ProjectionSink sink) {
    TokenMetadataResolver resolver = new TokenMetadataResolver(index, assetMetadata, offChain);
    int rows = 0;
    for (AssetId asset : index.mintedAssets()) {
      if (index.assetSupply(asset).compareTo(BigInteger.ZERO) <= 0) {
        continue;
      }
      var row = CntAssetMetadataRows.row(network, asset, resolver.resolve(asset));
      if (row.isPresent()) {
        sink.accept(ProjectionTableSpecs.CNT_ASSET_METADATA, row.get());
        rows++;
      }
    }
    return rows;
  }

  // ---------------------------------------------------------------------------------------------
  // Fast off-heap path. Two result-preserving optimisations over emitRows, for a from-genesis
  // mainnet export where the off-heap index is hundreds of GB and cache-cold:
  //
  //   1. Gate the CIP-68 lookup. Only a CIP-68 user token whose reference NFT (CIP-67 label 100)
  //      was minted can carry CIP-68 datum metadata; every other asset's metadata is CIP-25
  //      (already spilled) + CIP-26 (in-memory registry). The minted reference NFTs are collected
  //      once, in memory, from the single positive-supply scan; the resolver then skips the random
  //      matchesByAsset read for any asset whose reference NFT is absent — the read would find
  //      nothing anyway, so the emitted row is byte-identical.
  //
  //   2. Parallelise the residual lookups. The surviving reference reads are independent random
  //      reads whose cost is page-fault latency, not CPU; a bounded platform-thread pool keeps
  //      many outstanding so the disk stays busy. Output stays deterministic: assets are submitted
  //      in the (ascending asset-key) scan order and drained through a bounded in-order window, so
  //      rows are emitted in exactly the sequential order — only the sink-owning thread emits.
  // ---------------------------------------------------------------------------------------------

  private static final String EMIT_THREADS_PROPERTY = "bean.index.cnt.metadata.emit.threads";
  private static final int WINDOW_PER_THREAD = 8; // bounded look-ahead ⇒ bounded heap

  private static int emitRowsFast(
      String network,
      OffHeapIndex index,
      Cip25RecordSource assetMetadata,
      OffChainTokenMetadataSource offChain,
      ProjectionSink sink) {
    List<AssetId> assets = index.positiveSupplyAssets();
    Predicate<AssetId> referencePresent = referenceNftGate(assets);
    TokenMetadataResolver resolver =
        new TokenMetadataResolver(index, assetMetadata, offChain, referencePresent);

    int threads = Math.max(1, Math.min(emitThreads(), assets.size()));
    if (threads <= 1) {
      int rows = 0;
      for (AssetId asset : assets) {
        rows += emit(sink, resolveRow(network, asset, resolver));
      }
      return rows;
    }
    return emitParallelOrdered(network, assets, resolver, sink, threads);
  }

  /**
   * The gate predicate: {@code true} iff {@code reference} is a positive-supply CIP-67 label-100
   * reference NFT. CIP-68 resolution only ever queries label-100 reference assets, so the set need
   * hold only those — a small fraction of all assets — and membership is by {@link AssetId} value
   * equality, so it is exact.
   *
   * <p>Correctness rests on the export's from-genesis invariant: every asset that currently sits in
   * a UTxO was minted somewhere in the folded history, so it carries a positive {@code assetSupply}
   * entry (mints feed {@code assetSupply}; outputs feed {@code byAsset}). A reference NFT that
   * {@link Cip68#resolveWithProvenance} could resolve therefore always appears in {@code assets}
   * here, so skipping the lookup for a reference NFT absent from this set drops nothing — {@code
   * matchesByAsset} would have returned no live UTxO anyway. (A reference NFT fully burned has
   * supply 0 and no live UTxO, so its absence is equally harmless.)
   */
  private static Predicate<AssetId> referenceNftGate(List<AssetId> assets) {
    Set<AssetId> referenceNfts = new HashSet<>();
    for (AssetId asset : assets) {
      if (Cip67.labelOf(asset.assetName()).orElse(-1) == Cip67.LABEL_REFERENCE_NFT) {
        referenceNfts.add(asset);
      }
    }
    return referenceNfts::contains;
  }

  private static int emitParallelOrdered(
      String network,
      List<AssetId> assets,
      TokenMetadataResolver resolver,
      ProjectionSink sink,
      int threads) {
    ExecutorService pool = Executors.newFixedThreadPool(threads, daemonFactory());
    try {
      int windowCap = threads * WINDOW_PER_THREAD;
      ArrayDeque<Future<Optional<String>>> window = new ArrayDeque<>(windowCap + 1);
      Iterator<AssetId> it = assets.iterator();
      // Prime the look-ahead window with the first `windowCap` assets in scan order.
      while (it.hasNext() && window.size() < windowCap) {
        AssetId asset = it.next();
        window.add(pool.submit(() -> resolveRow(network, asset, resolver)));
      }
      int rows = 0;
      while (!window.isEmpty()) {
        rows += emit(sink, await(window.poll())); // drain the head in submission (scan) order
        if (it.hasNext()) {
          AssetId asset = it.next();
          window.add(pool.submit(() -> resolveRow(network, asset, resolver)));
        }
      }
      return rows;
    } finally {
      pool.shutdown();
    }
  }

  private static int emit(ProjectionSink sink, Optional<String> row) {
    if (row.isEmpty()) {
      return 0;
    }
    sink.accept(ProjectionTableSpecs.CNT_ASSET_METADATA, row.get());
    return 1;
  }

  private static Optional<String> resolveRow(
      String network, AssetId asset, TokenMetadataResolver resolver) {
    return CntAssetMetadataRows.row(network, asset, resolver.resolve(asset));
  }

  private static Optional<String> await(Future<Optional<String>> future) {
    try {
      return future.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while resolving CNT asset metadata", e);
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      throw new IllegalStateException("CNT asset metadata resolution failed", cause);
    }
  }

  /**
   * Bounded worker count for the parallel emit; overridable for tuning / tests, default = cores.
   */
  private static int emitThreads() {
    String override = System.getProperty(EMIT_THREADS_PROPERTY);
    if (override != null) {
      try {
        return Math.max(1, Integer.parseInt(override.trim()));
      } catch (NumberFormatException ignored) {
        // fall through to the default
      }
    }
    return Math.max(1, Runtime.getRuntime().availableProcessors());
  }

  private static ThreadFactory daemonFactory() {
    AtomicInteger n = new AtomicInteger();
    return runnable -> {
      Thread t = new Thread(runnable, "cnt-meta-emit-" + n.incrementAndGet());
      t.setDaemon(true);
      return t;
    };
  }

  private static OffChainTokenMetadataSource cip26Source(Cip26Registry cip26) {
    Cip26Registry registry = cip26 == null ? new Cip26Registry() : cip26;
    return asset -> registry.lookup(asset).map(CntAssetMetadataSnapshotProjection::offChain);
  }

  private static OffChainTokenMetadata offChain(Cip26Entry entry) {
    return new OffChainTokenMetadata(
        entry.name(),
        entry.ticker(),
        entry.description(),
        entry.decimals(),
        entry.url(),
        entry.logoBase64());
  }
}
