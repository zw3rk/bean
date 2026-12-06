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
 * CN8: the CIP-50 cap is {@code sigma' = min(sigma, z0, l * pR)} with the RAW relative pledge
 * {@code pR} (cardano-ledger 505fa722 {@code SnapShots.hs:132-141}); only {@code p' = min pR z0}
 * is capped. bean multiplied by the z0-capped pledge, under-paying a leverage below one.
 */
final class Regression_cn8_leverage_cap_uses_raw_pledge {

  // nOpt = 5 so z0 = 1/5; pool sigma = 1/5; pledge share pR = 2/5 > z0; a0 = 0 so maxPool = R * sigma'.
  private static final long R = 1000;
  private static final long TOTAL = 5000;
  private static final long POOL = 1000;
  private static final long PLEDGE = 2000;

  private static BigInteger pool(Ratio leverage) {
    return Rewards.optimalRewardExact(R, Ratio.ZERO, 5, PLEDGE, POOL, TOTAL, leverage);
  }

  /** (-) l = 1/4, pR = 2/5 > z0: sigma' = 1/10 (raw), not 1/20 (capped). */
  @Test
  void leverageBelowOneUsesRawPledgeShare() {
    assertEquals(BigInteger.valueOf(100), pool(Ratio.of(1, 4)));
  }

  /** (+) a leverage of one or more is unchanged: the cap does not bind. */
  @Test
  void leverageAtLeastOneIsUnchanged() {
    assertEquals(BigInteger.valueOf(200), pool(Ratio.of(2, 1)));
    assertEquals(
        BigInteger.valueOf(200),
        Rewards.optimalRewardExact(R, Ratio.ZERO, 5, PLEDGE, POOL, TOTAL));
  }

  /** (+) pR below z0 gives the same answer either way: sigma' = l * pR. */
  @Test
  void pledgeBelowZ0IsUnchanged() {
    assertEquals(
        BigInteger.valueOf(100),
        Rewards.optimalRewardExact(R, Ratio.ZERO, 5, 500, POOL, TOTAL, Ratio.of(1, 1)));
  }
}
