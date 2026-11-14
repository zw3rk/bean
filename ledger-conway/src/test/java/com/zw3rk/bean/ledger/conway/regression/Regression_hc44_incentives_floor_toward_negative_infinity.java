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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Rewards;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * HC44 — {@code Ratio.floor} truncated toward zero, which is not floor for a negative ratio, so
 * {@code Rewards.incentives} over negative reserves came out one lovelace too high. Upstream {@code
 * deltaR1 = rationalToCoinViaFloor (min 1 eta * rho * reserves)} (cardano-ledger {@code
 * a8202cd7f3}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:121-125}) is {@code
 * Coin . floor} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:141-142}): toward
 * negative infinity.
 */
final class Regression_hc44_incentives_floor_toward_negative_infinity {

  @Test
  void negativeReservesFloorNotTruncate() {
    // (−) before: -3 (truncation of -3.003).
    assertEquals(-4L, Rewards.incentives(Ratio.ONE, Ratio.of(3, 1000), -1001L));
  }

  @Test
  void ratioFloorIsTowardNegativeInfinity() {
    // (−) before: -3 for -7/2.
    assertEquals(BigInteger.valueOf(-4), Ratio.of(-7, 2).floor());
    assertEquals(-4L, Ratio.of(-7, 2).floorToLong());
    // (+) an integral negative ratio is unchanged.
    assertEquals(BigInteger.valueOf(-3), Ratio.of(-6, 2).floor());
  }

  @Test
  void nonNegativeValuesAreUnchanged() {
    // (+) control: the reward terms as they always are.
    assertEquals(3L, Rewards.incentives(Ratio.ONE, Ratio.of(3, 1000), 1001L));
    assertEquals(BigInteger.valueOf(3), Ratio.of(7, 2).floor());
    assertEquals(BigInteger.ZERO, Ratio.of(0, 5).floor());
  }
}
