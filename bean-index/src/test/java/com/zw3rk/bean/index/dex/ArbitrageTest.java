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
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Cross-pool arbitrage detection over latest pool states (rules 4/8). */
final class ArbitrageTest {

  private static final AssetId MIN = new AssetId(new byte[28], "MIN".getBytes(UTF_8));
  private static final AssetId SNEK = new AssetId(new byte[28], "SNEK".getBytes(UTF_8));

  /** An ADA/{@code token} pool: price = reserveB(token)/reserveA(ada). */
  private static PoolState pool(String id, AssetId token, long ada, long tok) {
    return new PoolState(
        Dex.MINSWAP_V1,
        id,
        Optional.empty(),
        BigInteger.valueOf(ada),
        Optional.of(token),
        BigInteger.valueOf(tok),
        3,
        1000,
        1,
        1,
        "tx");
  }

  @Test
  void detectsSpreadAcrossTwoPoolsOfAPair() {
    // ADA/MIN priced 10 on p1 and 11 on p2 → 10% spread.
    List<Arbitrage.Opportunity> ops =
        Arbitrage.find(List.of(pool("p1", MIN, 1000, 10_000), pool("p2", MIN, 1000, 11_000)), 0.05);
    assertEquals(1, ops.size());
    Arbitrage.Opportunity o = ops.get(0);
    assertEquals("p1", o.buyPoolId(), "buy the cheaper pool");
    assertEquals("p2", o.sellPoolId(), "sell the dearer pool");
    assertEquals(10.0, o.buyPrice(), 1e-9);
    assertEquals(11.0, o.sellPrice(), 1e-9);
    assertEquals(0.1, o.spreadFraction(), 1e-9);
  }

  @Test
  void spreadBelowThresholdIsNotReported() {
    assertTrue(
        Arbitrage.find(List.of(pool("p1", MIN, 1000, 10_000), pool("p2", MIN, 1000, 11_000)), 0.2)
            .isEmpty(),
        "10% spread < 20% threshold");
  }

  @Test
  void singlePoolPairHasNoArbitrage() {
    assertTrue(Arbitrage.find(List.of(pool("p1", MIN, 1000, 10_000)), 0.01).isEmpty());
  }

  @Test
  void differentPairsAreNotCompared() {
    // Two pools but different pairs (ADA/MIN, ADA/SNEK) → no arbitrage.
    assertTrue(
        Arbitrage.find(List.of(pool("p1", MIN, 1000, 10_000), pool("s1", SNEK, 1000, 99_000)), 0.01)
            .isEmpty());
  }
}
