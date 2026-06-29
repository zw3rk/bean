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
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;

/** Trusted Minswap V2 LP-token-to-pool-pair mapping. */
public record MinswapV2PoolPair(
    String poolId, AssetId lpAsset, Optional<AssetId> assetA, Optional<AssetId> assetB) {

  public MinswapV2PoolPair {
    Objects.requireNonNull(poolId, "poolId");
    Objects.requireNonNull(lpAsset, "lpAsset");
    assetA = assetA == null ? Optional.empty() : assetA;
    assetB = assetB == null ? Optional.empty() : assetB;
    if (!Arrays.equals(lpAsset.policyId(), MinswapV2.AUTHEN_POLICY)) {
      throw new IllegalArgumentException("Minswap V2 LP asset must use the authen policy");
    }
    String lpPoolId = HexFormat.of().formatHex(lpAsset.assetName());
    if (!poolId.equals(lpPoolId)) {
      throw new IllegalArgumentException("Minswap V2 pool id must match the LP asset name");
    }
    if (assetA.equals(assetB)) {
      throw new IllegalArgumentException("Minswap V2 pool pair requires two different assets");
    }
  }

  public static MinswapV2PoolPair fromPool(PoolState pool) {
    Objects.requireNonNull(pool, "pool");
    if (pool.dex() != Dex.MINSWAP_V2) {
      throw new IllegalArgumentException("pool must be Minswap V2");
    }
    return new MinswapV2PoolPair(
        pool.poolId(),
        new AssetId(MinswapV2.AUTHEN_POLICY, HexFormat.of().parseHex(pool.poolId())),
        pool.assetA(),
        pool.assetB());
  }
}
