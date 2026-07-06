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

import com.zw3rk.bean.index.cnt.Cip26Registry;
import com.zw3rk.bean.index.cnt.CntAssetRows;
import com.zw3rk.bean.index.projection.ProjectionContext;
import com.zw3rk.bean.index.projection.ProjectionSink;
import com.zw3rk.bean.index.projection.ProjectionTableSpecs;
import com.zw3rk.bean.index.projection.SnapshotProjection;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.Objects;

/** Snapshot projection for current CNT asset facts in {@code sentry.cnt_asset}. */
public final class CntAssetSnapshotProjection implements SnapshotProjection {

  private final Cip26Registry cip26;

  public CntAssetSnapshotProjection(Cip26Registry cip26) {
    this.cip26 = cip26 == null ? new Cip26Registry() : cip26;
  }

  @Override
  public void emit(ProjectionContext context, ProjectionSink sink) {
    emitFromQueryIndex(context, cip26, sink);
  }

  public static int emitFromQueryIndex(
      ProjectionContext context, Cip26Registry cip26, ProjectionSink sink) {
    Objects.requireNonNull(context, "context");
    Objects.requireNonNull(sink, "sink");
    QueryIndex index =
        context
            .index()
            .orElseThrow(
                () -> new IllegalArgumentException("CNT snapshot projection requires QueryIndex"));
    Cip26Registry registry = cip26 == null ? new Cip26Registry() : cip26;
    return index.read(() -> emitRows(context.network(), index, registry, sink));
  }

  private static int emitRows(
      String network, QueryIndex index, Cip26Registry cip26, ProjectionSink sink) {
    int rows = 0;
    for (AssetId asset : index.mintedAssets()) {
      if (index.assetSupply(asset).compareTo(BigInteger.ZERO) > 0) {
        sink.accept(ProjectionTableSpecs.CNT_ASSET, CntAssetRows.row(network, index, asset, cip26));
        rows++;
      }
    }
    return rows;
  }
}
