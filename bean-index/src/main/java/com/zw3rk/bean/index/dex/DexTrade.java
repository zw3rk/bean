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
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.Objects;
import java.util.Optional;

/**
 * A swap executed against a DEX pool (ADR-0028) — reconstructed from the pool's reserve change
 * between two consecutive states (see {@link Swaps}). {@code amountIn} is what entered the pool
 * (the trader paid), {@code amountOut} what left it (the trader received). An asset side is {@link
 * Optional#empty()} when it is ADA.
 *
 * <p>This is the <b>net</b> trade for a pool over one block; a batcher may fill several orders into
 * the same pool in one tx, so this is the aggregate (sufficient for volume/OHLC). Per-order detail
 * needs the order-datum decode, which is layered on later.
 */
public record DexTrade(
    Dex dex,
    String poolId,
    Optional<AssetId> assetIn,
    BigInteger amountIn,
    Optional<AssetId> assetOut,
    BigInteger amountOut,
    long slot,
    long blockNo,
    String txId,
    Optional<OrderDetail> orderDetail) {

  public DexTrade {
    orderDetail = orderDetail == null ? Optional.empty() : orderDetail;
  }

  public DexTrade(
      Dex dex,
      String poolId,
      Optional<AssetId> assetIn,
      BigInteger amountIn,
      Optional<AssetId> assetOut,
      BigInteger amountOut,
      long slot,
      long blockNo,
      String txId) {
    this(
        dex,
        poolId,
        assetIn,
        amountIn,
        assetOut,
        amountOut,
        slot,
        blockNo,
        txId,
        Optional.empty());
  }

  /** The ADA-side amount of this trade (the natural volume denominator), if either side is ADA. */
  public Optional<BigInteger> adaVolume() {
    if (assetIn.isEmpty()) {
      return Optional.of(amountIn);
    }
    if (assetOut.isEmpty()) {
      return Optional.of(amountOut);
    }
    return Optional.empty();
  }

  public DexTrade withOrderDetail(OrderDetail detail) {
    Objects.requireNonNull(detail, "detail");
    return new DexTrade(
        dex,
        poolId,
        assetIn,
        amountIn,
        assetOut,
        amountOut,
        slot,
        blockNo,
        txId,
        Optional.of(detail));
  }

  /**
   * Per-order fields layered on top of the aggregate pool-delta row. For AMMs that only expose a net
   * reserve delta this is absent; transaction-context decoders can fill it when one consumed order is
   * proven to explain the pool movement.
   */
  public record OrderDetail(
      String orderRef,
      BigInteger grossInputAmount,
      BigInteger grossOutputAmount,
      BigInteger minimumOutputAmount,
      BigInteger payoutAmount,
      String feeSide) {
    public OrderDetail {
      Objects.requireNonNull(orderRef, "orderRef");
      Objects.requireNonNull(grossInputAmount, "grossInputAmount");
      Objects.requireNonNull(grossOutputAmount, "grossOutputAmount");
      Objects.requireNonNull(minimumOutputAmount, "minimumOutputAmount");
      Objects.requireNonNull(payoutAmount, "payoutAmount");
      Objects.requireNonNull(feeSide, "feeSide");
    }
  }
}
