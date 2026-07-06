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
import java.util.Objects;

/** Snapshot projection for source-bearing CNT metadata in {@code sentry.cnt_asset_metadata}. */
public final class CntAssetMetadataSnapshotProjection implements SnapshotProjection {

  private final AssetMetadataProjection assetMetadata;
  private final OffChainTokenMetadataSource offChain;

  public CntAssetMetadataSnapshotProjection(
      AssetMetadataProjection assetMetadata, OffChainTokenMetadataSource offChain) {
    this.assetMetadata = assetMetadata;
    this.offChain = offChain == null ? OffChainTokenMetadataSource.NONE : offChain;
  }

  @Override
  public void emit(ProjectionContext context, ProjectionSink sink) {
    emitFromQueryIndex(context, assetMetadata, offChain, sink);
  }

  public static int emitFromQueryIndex(
      ProjectionContext context,
      AssetMetadataProjection assetMetadata,
      Cip26Registry cip26,
      ProjectionSink sink) {
    return emitFromQueryIndex(context, assetMetadata, cip26Source(cip26), sink);
  }

  public static int emitFromQueryIndex(
      ProjectionContext context,
      AssetMetadataProjection assetMetadata,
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
      AssetMetadataProjection assetMetadata,
      Cip26Registry cip26,
      ProjectionSink sink) {
    Objects.requireNonNull(network, "network");
    Objects.requireNonNull(index, "index");
    Objects.requireNonNull(sink, "sink");
    return emitRows(network, index, assetMetadata, cip26Source(cip26), sink);
  }

  private static int emitRows(
      String network,
      QueryIndex index,
      AssetMetadataProjection assetMetadata,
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
