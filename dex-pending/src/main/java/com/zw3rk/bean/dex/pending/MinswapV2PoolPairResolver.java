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
package com.zw3rk.bean.dex.pending;

import com.zw3rk.bean.ledger.conway.AssetId;

/**
 * Resolves a Minswap V2 LP asset from an order datum to trusted live pool-pair context.
 *
 * <p>Implementations must return {@link MinswapV2PoolPairContext.Status#CURRENT_UNAMBIGUOUS} only
 * when the LP asset maps to exactly one current pool output with a decoded asset pair. Missing,
 * ambiguous, stale, and hash-only pool context must be reported as non-current statuses so pending
 * orders stay visible without decoded intent.
 */
@FunctionalInterface
public interface MinswapV2PoolPairResolver {

  MinswapV2PoolPairContext resolve(AssetId lpAsset);

  static MinswapV2PoolPairResolver none() {
    return ignored -> MinswapV2PoolPairContext.missing();
  }
}
