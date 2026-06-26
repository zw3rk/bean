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

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Bounded SundaeSwap V3 scoop decoder.
 *
 * <p>This deliberately does not register SundaeSwap V3 in the production {@link DexRegistry}. It
 * proves the transaction-context seam needed beyond reserve-delta-only reconstruction: a current
 * pool output and one consumed swap-order datum must agree before the aggregate {@link DexTrade} is
 * emitted.
 */
public final class SundaeSwapV3TradeDecoder {

  private final SundaeSwapV3 def;

  public SundaeSwapV3TradeDecoder() {
    this(new SundaeSwapV3());
  }

  SundaeSwapV3TradeDecoder(SundaeSwapV3 def) {
    this.def = Objects.requireNonNull(def, "def");
  }

  /**
   * Decode one aggregate pool-delta trade only when the consumed order datum validates the direction
   * and minimum receive side. Multiple matching order datums are ambiguous under the current
   * aggregate {@link DexTrade} shape and fail closed.
   */
  public Optional<DexTrade> decode(
      long slot,
      long blockNo,
      Transaction tx,
      PoolState previousPool,
      List<byte[]> consumedOrderDatums) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(previousPool, "previousPool");
    Objects.requireNonNull(consumedOrderDatums, "consumedOrderDatums");
    if (previousPool.dex() != Dex.SUNDAESWAP_V3) {
      return Optional.empty();
    }
    Optional<PoolState> current = currentPool(slot, blockNo, tx, previousPool.poolId());
    if (current.isEmpty() || !sameAssetPair(previousPool, current.get())) {
      return Optional.empty();
    }
    Optional<DexTrade> trade = Swaps.fromDelta(previousPool, current.get());
    if (trade.isEmpty()) {
      return Optional.empty();
    }
    return exactlyOneMatchingOrder(previousPool.poolId(), trade.get(), consumedOrderDatums)
        .map(ignored -> trade.get());
  }

  private Optional<PoolState> currentPool(long slot, long blockNo, Transaction tx, String poolId) {
    String txId = HexFormat.of().formatHex(tx.txId());
    List<PoolState> matches = new ArrayList<>();
    for (Transaction.Output o : tx.outputs()) {
      byte[] inline = o.datum() == null ? null : o.datum().inline();
      def.decodePool(
              o.value().multiAsset(), o.value().coin(), inline, o.address(), slot, blockNo, txId)
          .filter(p -> p.poolId().equals(poolId))
          .ifPresent(matches::add);
    }
    return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
  }

  private Optional<SundaeSwapV3.SwapOrder> exactlyOneMatchingOrder(
      String poolId, DexTrade trade, List<byte[]> consumedOrderDatums) {
    List<SundaeSwapV3.SwapOrder> matching = new ArrayList<>();
    for (byte[] datum : consumedOrderDatums) {
      def.decodeSwapOrder(datum)
          .filter(order -> matches(poolId, trade, order))
          .ifPresent(matching::add);
    }
    return matching.size() == 1 ? Optional.of(matching.get(0)) : Optional.empty();
  }

  private static boolean matches(String poolId, DexTrade trade, SundaeSwapV3.SwapOrder order) {
    if (order.poolId().isPresent() && !order.poolId().orElseThrow().equals(poolId)) {
      return false;
    }
    if (!sameAsset(order.offer().asset(), trade.assetIn())
        || !sameAsset(order.minReceived().asset(), trade.assetOut())) {
      return false;
    }
    return order.offer().amount().compareTo(trade.amountIn()) >= 0
        && trade.amountOut().compareTo(order.minReceived().amount()) >= 0;
  }

  private static boolean sameAssetPair(PoolState before, PoolState after) {
    return sameAsset(before.assetA(), after.assetA()) && sameAsset(before.assetB(), after.assetB());
  }

  private static boolean sameAsset(Optional<AssetId> a, Optional<AssetId> b) {
    return Objects.equals(a, b);
  }
}
