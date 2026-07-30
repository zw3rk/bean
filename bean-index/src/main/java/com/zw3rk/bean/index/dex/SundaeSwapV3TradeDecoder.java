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
import com.zw3rk.bean.kalxas.adapter.LedgerValueAdapter;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Bounded SundaeSwap V3 scoop decoder.
 *
 * <p>SundaeSwap V3 is registered separately as a {@link DexDef}. This decoder provides the
 * transaction context needed beyond reserve-delta-only reconstruction: a current pool output and
 * one consumed swap-order datum must agree before the aggregate {@link DexTrade} is emitted.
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
   * Decode one aggregate pool-delta trade only when the consumed order datum validates the
   * direction and minimum receive side. Multiple matching order datums are ambiguous under the
   * current aggregate {@link DexTrade} shape and fail closed.
   */
  public Optional<DexTrade> decode(
      long slot,
      long blockNo,
      Transaction tx,
      LedgerTransactionProjection.TransactionView projected,
      PoolState previousPool,
      List<byte[]> consumedOrderDatums) {
    return decodeConsumedOrders(
        slot,
        blockNo,
        tx,
        projected,
        previousPool,
        consumedOrderDatums.stream().map(datum -> new ConsumedOrder("", datum)).toList());
  }

  public Optional<DexTrade> decodeConsumedOrders(
      long slot,
      long blockNo,
      Transaction tx,
      LedgerTransactionProjection.TransactionView projected,
      PoolState previousPool,
      List<ConsumedOrder> consumedOrders) {
    DexTransactionProjection.requireMatching(tx, projected);
    Objects.requireNonNull(previousPool, "previousPool");
    Objects.requireNonNull(consumedOrders, "consumedOrders");
    if (previousPool.dex() != Dex.SUNDAESWAP_V3) {
      return Optional.empty();
    }
    Optional<PoolState> current = currentPool(slot, blockNo, projected, previousPool.poolId());
    if (current.isEmpty() || !sameAssetPair(previousPool, current.get())) {
      return Optional.empty();
    }
    Optional<DexTrade> trade = Swaps.fromDelta(previousPool, current.get());
    if (trade.isEmpty()) {
      return Optional.empty();
    }
    return exactlyOneMatchingOrder(previousPool.poolId(), trade.get(), consumedOrders)
        .map(match -> trade.get().withOrderDetail(orderDetail(previousPool, trade.get(), match)));
  }

  private Optional<PoolState> currentPool(
      long slot,
      long blockNo,
      LedgerTransactionProjection.TransactionView projected,
      String poolId) {
    LedgerIndexingProjection.IndexingView indexing =
        LedgerIndexingProjection.fromEraNeutralStandalone(projected.standaloneCbor());
    String txId = HexFormat.of().formatHex(indexing.transaction().txId());
    List<PoolState> matches = new ArrayList<>();
    for (LedgerIndexingProjection.Output projectedOutput : indexing.declared().outputs()) {
      byte[] inline =
          projectedOutput
              .datum()
              .filter(LedgerIndexingProjection.InlineDatum.class::isInstance)
              .map(LedgerIndexingProjection.InlineDatum.class::cast)
              .map(LedgerIndexingProjection.InlineDatum::cbor)
              .orElse(null);
      def.decodePool(
              LedgerValueAdapter.multiAsset(projectedOutput.value()),
              projectedOutput.value().lovelace(),
              inline,
              projectedOutput.address(),
              slot,
              blockNo,
              txId)
          .filter(p -> p.poolId().equals(poolId))
          .ifPresent(matches::add);
    }
    return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
  }

  private Optional<MatchedOrder> exactlyOneMatchingOrder(
      String poolId, DexTrade trade, List<ConsumedOrder> consumedOrders) {
    List<MatchedOrder> matching = new ArrayList<>();
    for (ConsumedOrder consumed : consumedOrders) {
      def.decodeSwapOrder(consumed.datum())
          .filter(order -> matches(poolId, trade, order))
          .map(order -> new MatchedOrder(consumed, order))
          .ifPresent(matching::add);
    }
    return matching.size() == 1 ? Optional.of(matching.get(0)) : Optional.empty();
  }

  private static DexTrade.OrderDetail orderDetail(
      PoolState previousPool, DexTrade trade, MatchedOrder match) {
    return new DexTrade.OrderDetail(
        match.consumed().ref(),
        match.order().offer().amount(),
        trade.amountOut(),
        match.order().minReceived().amount(),
        trade.amountOut(),
        feeSide(previousPool, trade));
  }

  private static String feeSide(PoolState previousPool, DexTrade trade) {
    if (!previousPool.hasDirectionalFees()) {
      return "symmetric";
    }
    if (sameAsset(trade.assetIn(), previousPool.assetA())
        && sameAsset(trade.assetOut(), previousPool.assetB())) {
      return "bid";
    }
    if (sameAsset(trade.assetIn(), previousPool.assetB())
        && sameAsset(trade.assetOut(), previousPool.assetA())) {
      return "ask";
    }
    return "directional";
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

  public record ConsumedOrder(String ref, byte[] datum) {
    public ConsumedOrder {
      Objects.requireNonNull(ref, "ref");
      Objects.requireNonNull(datum, "datum");
      datum = datum.clone();
    }

    @Override
    public byte[] datum() {
      return datum.clone();
    }
  }

  private record MatchedOrder(ConsumedOrder consumed, SundaeSwapV3.SwapOrder order) {}
}
