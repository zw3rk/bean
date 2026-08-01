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

import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Opt-in SundaeSwap V3 tx-context decoder for registered pools that require spent-output context.
 */
final class SundaeSwapV3ContextTradeDecoder implements DexTransactionContextTradeDecoder {

  private final SundaeSwapV3 def;
  private final SundaeSwapV3TradeDecoder tradeDecoder;

  SundaeSwapV3ContextTradeDecoder() {
    this(new SundaeSwapV3(), new SundaeSwapV3TradeDecoder());
  }

  SundaeSwapV3ContextTradeDecoder(SundaeSwapV3 def, SundaeSwapV3TradeDecoder tradeDecoder) {
    this.def = Objects.requireNonNull(def, "def");
    this.tradeDecoder = Objects.requireNonNull(tradeDecoder, "tradeDecoder");
  }

  @Override
  public List<DexTrade> decode(
      long slot, long blockNo, LedgerIndexingProjection.IndexingView indexing, QueryIndex index) {
    LedgerTransactionProjection.TransactionView transaction =
        DexTransactionProjection.requireUsable(indexing);
    Objects.requireNonNull(index, "index");
    try {
      List<PoolState> previousPools = new ArrayList<>();
      List<SundaeSwapV3TradeDecoder.ConsumedOrder> orders = new ArrayList<>();
      for (LedgerTransactionProjection.Input input : transaction.inputs()) {
        OutputRef ref = OutputRef.projected(input.txId(), input.index());
        Optional<Match> match = index.getMatch(ref);
        if (match.isEmpty()) {
          continue;
        }
        addPreviousPool(previousPools, match.get(), index);
        addOrder(orders, ref, match.get(), index);
      }
      if (previousPools.isEmpty() || orders.isEmpty()) {
        return List.of();
      }
      Map<String, DexTrade> out = new LinkedHashMap<>();
      for (PoolState previous : previousPools) {
        tradeDecoder
            .decodeConsumedOrders(slot, blockNo, indexing, previous, orders)
            .ifPresent(t -> out.put(DexTradeTracker.tradeKey(t), t));
      }
      return List.copyOf(out.values());
    } catch (RuntimeException e) {
      return List.of();
    }
  }

  private void addPreviousPool(List<PoolState> previousPools, Match match, QueryIndex index) {
    Optional<byte[]> datum = datum(match, index);
    if (datum.isEmpty()) {
      return;
    }
    def.decodePool(
            match.assets(),
            match.coin(),
            datum.get(),
            match.address(),
            match.createdAt().slot(),
            0,
            match.ref().txIdHex())
        .ifPresent(previousPools::add);
  }

  private void addOrder(
      List<SundaeSwapV3TradeDecoder.ConsumedOrder> orders,
      OutputRef ref,
      Match match,
      QueryIndex index) {
    if (!def.isOrderAddress(match.address())) {
      return;
    }
    datum(match, index)
        .map(datum -> new SundaeSwapV3TradeDecoder.ConsumedOrder(orderRef(ref), datum))
        .ifPresent(orders::add);
  }

  private Optional<byte[]> datum(Match match, QueryIndex index) {
    byte[] inline = match.datum().inline();
    if (inline != null) {
      return Optional.of(inline);
    }
    byte[] hash = match.datum().hash();
    return hash == null ? Optional.empty() : index.datum(hash);
  }

  private static String orderRef(OutputRef ref) {
    return ref.txIdHex() + "#" + ref.index();
  }
}
