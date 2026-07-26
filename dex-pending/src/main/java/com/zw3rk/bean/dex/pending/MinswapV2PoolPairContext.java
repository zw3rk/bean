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

import java.util.Objects;
import java.util.Optional;

/** Result of resolving Minswap V2 LP-token context for pending-order intent decoding. */
public record MinswapV2PoolPairContext(Status status, Optional<MinswapV2PoolPair> poolPair) {

  public enum Status {
    CURRENT_UNAMBIGUOUS,
    MISSING,
    AMBIGUOUS,
    STALE,
    HASH_ONLY
  }

  public MinswapV2PoolPairContext {
    Objects.requireNonNull(status, "status");
    poolPair = poolPair == null ? Optional.empty() : poolPair;
    if (status == Status.CURRENT_UNAMBIGUOUS && poolPair.isEmpty()) {
      throw new IllegalArgumentException("current unambiguous Minswap V2 context requires a pair");
    }
  }

  public static MinswapV2PoolPairContext current(MinswapV2PoolPair poolPair) {
    return new MinswapV2PoolPairContext(
        Status.CURRENT_UNAMBIGUOUS, Optional.of(Objects.requireNonNull(poolPair, "poolPair")));
  }

  public static MinswapV2PoolPairContext missing() {
    return new MinswapV2PoolPairContext(Status.MISSING, Optional.empty());
  }

  public static MinswapV2PoolPairContext ambiguous() {
    return new MinswapV2PoolPairContext(Status.AMBIGUOUS, Optional.empty());
  }

  public static MinswapV2PoolPairContext stale(MinswapV2PoolPair poolPair) {
    return new MinswapV2PoolPairContext(
        Status.STALE, Optional.of(Objects.requireNonNull(poolPair, "poolPair")));
  }

  public static MinswapV2PoolPairContext hashOnly() {
    return new MinswapV2PoolPairContext(Status.HASH_ONLY, Optional.empty());
  }

  public boolean isCurrentUnambiguous() {
    return status == Status.CURRENT_UNAMBIGUOUS && poolPair.isPresent();
  }
}
