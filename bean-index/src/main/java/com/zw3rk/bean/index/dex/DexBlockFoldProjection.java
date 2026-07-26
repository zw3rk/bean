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
package com.zw3rk.bean.index.dex;

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.projection.BlockFoldProjection;
import com.zw3rk.bean.index.projection.ProjectionContext;
import com.zw3rk.bean.index.projection.ProjectionSink;
import com.zw3rk.bean.index.projection.ProjectionTableSpecs;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Forward-only DEX JSONEachRow export over an ordered block stream. */
public final class DexBlockFoldProjection implements BlockFoldProjection {

  private final DexCntEnricher enricher;
  private final Optional<Dex> dexFilter;

  public DexBlockFoldProjection(DexRegistry registry) {
    this(
        registry,
        null,
        DexTransactionContextTradeDecoders.none(),
        DexTransactionContextOrderBookFillDecoders.none(),
        Optional.empty());
  }

  public DexBlockFoldProjection(
      DexRegistry registry,
      QueryIndex contextIndex,
      List<DexTransactionContextTradeDecoder> contextTradeDecoders,
      List<DexTransactionContextOrderBookFillDecoder> contextOrderBookFillDecoders,
      Optional<Dex> dexFilter) {
    this.enricher =
        new DexCntEnricher(
            Objects.requireNonNull(registry, "registry"),
            contextIndex,
            contextTradeDecoders,
            contextOrderBookFillDecoders);
    this.dexFilter = Objects.requireNonNull(dexFilter, "dexFilter");
  }

  @Override
  public void apply(ProjectionContext context, IngestBlock block, ProjectionSink sink) {
    Objects.requireNonNull(context, "context");
    Objects.requireNonNull(block, "block");
    Objects.requireNonNull(sink, "sink");
    writeRows(context.network(), enricher.enrich(block), sink, dexFilter);
  }

  public static void writeRows(
      String network,
      DexCntEnricher.BlockDexRows rows,
      ProjectionSink sink,
      Optional<Dex> dexFilter) {
    Objects.requireNonNull(network, "network");
    Objects.requireNonNull(rows, "rows");
    Objects.requireNonNull(sink, "sink");
    Objects.requireNonNull(dexFilter, "dexFilter");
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
}
