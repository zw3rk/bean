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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.math.BigInteger;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Net-delta swap reconstruction: direction + amounts from a pool's reserve change (rules 4/8). */
final class SwapsTest {

  private static final AssetId MIN = new AssetId(new byte[28], "MIN".getBytes(UTF_8));

  /** An ADA/MIN pool: reserveA = ada (the ADA side), reserveB = min. */
  private static PoolState pool(long ada, long min, long slot, long blockNo, String poolId) {
    return new PoolState(
        Dex.MINSWAP_V1,
        poolId,
        Optional.empty(), // assetA = ADA
        BigInteger.valueOf(ada),
        Optional.of(MIN),
        BigInteger.valueOf(min),
        3,
        1000,
        slot,
        blockNo,
        "tx" + blockNo);
  }

  @Test
  void buyTokenWithAda() {
    DexTrade t =
        Swaps.fromDelta(pool(1000, 100, 1, 1, "p"), pool(1100, 91, 2, 2, "p")).orElseThrow();
    assertTrue(t.assetIn().isEmpty(), "paid ADA in");
    assertEquals(BigInteger.valueOf(100), t.amountIn());
    assertEquals(MIN, t.assetOut().orElseThrow(), "received MIN");
    assertEquals(BigInteger.valueOf(9), t.amountOut());
    assertEquals(Optional.of(BigInteger.valueOf(100)), t.adaVolume());
    assertEquals(2, t.blockNo());
  }

  @Test
  void sellTokenForAda() {
    DexTrade t =
        Swaps.fromDelta(pool(1000, 100, 1, 1, "p"), pool(900, 112, 2, 2, "p")).orElseThrow();
    assertEquals(MIN, t.assetIn().orElseThrow(), "paid MIN in");
    assertEquals(BigInteger.valueOf(12), t.amountIn());
    assertTrue(t.assetOut().isEmpty(), "received ADA");
    assertEquals(BigInteger.valueOf(100), t.amountOut());
    assertEquals(Optional.of(BigInteger.valueOf(100)), t.adaVolume());
  }

  @Test
  void liquidityAddIsNotASwap() {
    assertTrue(
        Swaps.fromDelta(pool(1000, 100, 1, 1, "p"), pool(1100, 110, 2, 2, "p")).isEmpty(),
        "both reserves up = add liquidity, not a swap");
  }

  @Test
  void noMovementIsNotASwap() {
    assertTrue(Swaps.fromDelta(pool(1000, 100, 1, 1, "p"), pool(1000, 100, 2, 2, "p")).isEmpty());
  }

  @Test
  void differentPoolIsNotComparable() {
    assertTrue(Swaps.fromDelta(pool(1000, 100, 1, 1, "p1"), pool(1100, 91, 2, 2, "p2")).isEmpty());
  }
}
