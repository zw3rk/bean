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
 * A consumed order-book fill proven from full transaction context. This is not an AMM reserve-delta
 * swap and must be written to {@code sentry.dex_orderbook_fill}, not {@code sentry.dex_swap}.
 */
public record DexOrderBookFill(
    Dex dex,
    String txId,
    String orderRef,
    int fillIndex,
    String orderVersion,
    String redeemerAction,
    String configRef,
    Optional<AssetId> assetIn,
    BigInteger amountIn,
    Optional<AssetId> assetOut,
    BigInteger amountOut,
    BigInteger makerFee,
    BigInteger takerFee,
    BigInteger containedFee,
    String payoutAddress,
    String payoutRef,
    String oracleRef,
    String oracleMetadata,
    long slot,
    long blockNo) {

  public DexOrderBookFill {
    Objects.requireNonNull(dex, "dex");
    txId = requiredText(txId, "txId");
    orderRef = requiredText(orderRef, "orderRef");
    if (fillIndex < 0) {
      throw new IllegalArgumentException("fillIndex must be non-negative");
    }
    orderVersion = nullableText(orderVersion);
    redeemerAction = nullableText(redeemerAction);
    configRef = nullableText(configRef);
    assetIn = assetIn == null ? Optional.empty() : assetIn;
    assetOut = assetOut == null ? Optional.empty() : assetOut;
    amountIn = nonNegative(amountIn, "amountIn");
    amountOut = nonNegative(amountOut, "amountOut");
    makerFee = nonNegative(makerFee, "makerFee");
    takerFee = nonNegative(takerFee, "takerFee");
    containedFee = nonNegative(containedFee, "containedFee");
    payoutAddress = nullableText(payoutAddress);
    payoutRef = nullableText(payoutRef);
    oracleRef = nullableText(oracleRef);
    oracleMetadata = nullableText(oracleMetadata);
    if (slot < 0) {
      throw new IllegalArgumentException("slot must be non-negative");
    }
    if (blockNo < 0) {
      throw new IllegalArgumentException("blockNo must be non-negative");
    }
  }

  /** The ADA-side amount of this fill, if either side is ADA. */
  public Optional<BigInteger> adaVolume() {
    if (assetIn.isEmpty()) {
      return Optional.of(amountIn);
    }
    if (assetOut.isEmpty()) {
      return Optional.of(amountOut);
    }
    return Optional.empty();
  }

  private static String requiredText(String value, String name) {
    String text = nullableText(value);
    if (text.isBlank()) {
      throw new IllegalArgumentException(name + " is required");
    }
    return text;
  }

  private static String nullableText(String value) {
    return value == null ? "" : value;
  }

  private static BigInteger nonNegative(BigInteger value, String name) {
    Objects.requireNonNull(value, name);
    if (value.signum() < 0) {
      throw new IllegalArgumentException(name + " must be non-negative");
    }
    return value;
  }
}
