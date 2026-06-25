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

import java.math.BigInteger;
import java.util.Optional;

/**
 * Reconstructs a {@link DexTrade} from a pool's reserve change between two consecutive {@link
 * PoolState}s (ADR-0028). A swap moves the pool's two reserves in <b>opposite</b> directions — one
 * up (paid in), one down (taken out) — so the signed deltas identify the direction and amounts,
 * with no order-datum parsing needed and identically for every AMM DEX. A same-direction change
 * (both up = add-liquidity, both down = remove) or no change is not a swap.
 */
public final class Swaps {

  private Swaps() {}

  /** The net swap between {@code before} and {@code after} for the same pool, if it is a swap. */
  public static Optional<DexTrade> fromDelta(PoolState before, PoolState after) {
    if (!before.poolId().equals(after.poolId())) {
      return Optional.empty();
    }
    BigInteger dA = after.reserveA().subtract(before.reserveA());
    BigInteger dB = after.reserveB().subtract(before.reserveB());
    if (dA.signum() > 0 && dB.signum() < 0) {
      // A paid in, B taken out.
      return Optional.of(
          new DexTrade(
              after.dex(),
              after.poolId(),
              after.assetA(),
              dA,
              after.assetB(),
              dB.negate(),
              after.slot(),
              after.blockNo(),
              after.txId()));
    }
    if (dB.signum() > 0 && dA.signum() < 0) {
      // B paid in, A taken out.
      return Optional.of(
          new DexTrade(
              after.dex(),
              after.poolId(),
              after.assetB(),
              dB,
              after.assetA(),
              dA.negate(),
              after.slot(),
              after.blockNo(),
              after.txId()));
    }
    return Optional.empty(); // not a swap (liquidity add/remove or no movement)
  }
}
