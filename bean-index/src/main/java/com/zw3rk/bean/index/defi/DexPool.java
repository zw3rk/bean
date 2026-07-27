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
package com.zw3rk.bean.index.defi;

import com.zw3rk.bean.kalxas.model.AssetId;
import java.math.BigInteger;
import java.util.Objects;

/**
 * A decoded AMM liquidity pool (ADR-0011, Tier&nbsp;3) — an ADA/token constant-product pool's
 * reserves, from which the spot price follows. The reserves are the tradable amounts (the
 * non-tradable min-UTxO/batching ADA padding has already been subtracted by the adapter, per the
 * Minswap-style {@code DEFAULT_POOL_ADA} caveat). Spot price of one token = {@code adaReserve /
 * tokenReserve} lovelace (constant product: the price of an asset is the ratio of the other reserve
 * to its own).
 */
public record DexPool(
    String protocol, BigInteger adaReserve, AssetId token, BigInteger tokenReserve) {

  public DexPool {
    Objects.requireNonNull(protocol, "protocol");
    Objects.requireNonNull(adaReserve, "adaReserve");
    Objects.requireNonNull(token, "token");
    Objects.requireNonNull(tokenReserve, "tokenReserve");
    if (adaReserve.signum() < 0) {
      throw new IllegalArgumentException("adaReserve must be non-negative");
    }
    if (tokenReserve.signum() <= 0) {
      throw new IllegalArgumentException("tokenReserve must be positive (empty pool has no price)");
    }
  }

  /** Spot price of one token in lovelace ({@code adaReserve / tokenReserve}). */
  public double priceLovelacePerToken() {
    return adaReserve.doubleValue() / tokenReserve.doubleValue();
  }
}
