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
import org.junit.jupiter.api.Test;

/**
 * Regression for LED-9 (2026-07-15 deep code+security review): {@link Rewards#apparentPerformance}
 * was missing the decentralization cap — cardano-ledger's {@code mkApparentPerformance} returns
 * {@code 1} when {@code d ≥ 0.8}, but bean computed {@code beta · activeStake / poolStake}
 * unconditionally, ignoring {@code d}. The per-pool caller ({@code RewardsCalculator}) never passed
 * {@code d}.
 *
 * <p><b>Reference</b> ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs}):
 *
 * <pre>{@code
 * mkApparentPerformance d_ sigma blocksN blocksTotal
 *   | sigma == 0            = 0
 *   | unboundRational d_<0.8 = beta / sigma
 *   | otherwise             = 1
 *   where beta = blocksN / max 1 blocksTotal
 * }</pre>
 *
 * <p><b>Scope.</b> This only bites from-genesis <em>mainnet</em> early-Shelley reward replay
 * (epochs ~208–221, where {@code d} interpolates {@code 1.0 → 0.8}); on the {@code d = 0} Praos
 * nets bean runs today the cap is inert, so the fix is a byte-exact no-op there (guarded by the
 * {@code d = 0} cases below).
 */
final class Regression_led9_apparent_performance_d_cap {

  // beta · activeStake / poolStake with the fixture below = (1/10) · 1000/500 = 1/5.
  private static final Ratio BETA = Ratio.of(1, 10);
  private static final long ACTIVE_STAKE = 1000L;
  private static final long POOL_STAKE = 500L;
  private static final Ratio UNCAPPED = Ratio.of(1, 5);

  /**
   * (i) {@code d ≥ 0.8 ⇒ 1}. The pre-fix uncapped code returned {@code 1/5} here — this is the
   * red-first assertion that fails without the {@code d}-cap. Equality at exactly {@code 4/5} is
   * included since the ledger's {@code otherwise} branch covers {@code d ≥ 0.8}, not {@code > 0.8}.
   */
  @Test
  void dAtOrAboveEightTenthsForcesOne() {
    assertEquals(
        Ratio.ONE,
        Rewards.apparentPerformance(BETA, ACTIVE_STAKE, POOL_STAKE, Ratio.of(4, 5)),
        "d == 0.8 ⇒ apparent performance forced to 1");
    assertEquals(
        Ratio.ONE,
        Rewards.apparentPerformance(BETA, ACTIVE_STAKE, POOL_STAKE, Ratio.of(9, 10)),
        "d = 0.9 ⇒ apparent performance forced to 1");
    assertEquals(
        Ratio.ONE,
        Rewards.apparentPerformance(BETA, ACTIVE_STAKE, POOL_STAKE, Ratio.ONE),
        "d = 1.0 (early-Shelley genesis) ⇒ apparent performance forced to 1");
  }

  /**
   * (ii) {@code d = 0} is byte-exact {@code beta · activeStake / poolStake} — the Conway/Praos path
   * bean runs today must be unchanged. The 3-arg overload is exactly this {@code d = 0} case.
   */
  @Test
  void dZeroIsUnchangedBetaOverSigma() {
    assertEquals(UNCAPPED, Rewards.apparentPerformance(BETA, ACTIVE_STAKE, POOL_STAKE, Ratio.ZERO));
    assertEquals(UNCAPPED, Rewards.apparentPerformance(BETA, ACTIVE_STAKE, POOL_STAKE));
    assertEquals(
        Rewards.apparentPerformance(BETA, ACTIVE_STAKE, POOL_STAKE),
        Rewards.apparentPerformance(BETA, ACTIVE_STAKE, POOL_STAKE, Ratio.ZERO));
  }

  /**
   * (iii) A boundary {@code d} just below {@code 0.8} still uses {@code beta / sigma} (the cap is a
   * step at {@code 0.8}, not a scaling). {@code 79/100} and {@code 3/4} both stay uncapped.
   */
  @Test
  void dJustBelowEightTenthsStaysBetaOverSigma() {
    assertEquals(
        UNCAPPED, Rewards.apparentPerformance(BETA, ACTIVE_STAKE, POOL_STAKE, Ratio.of(79, 100)));
    assertEquals(
        UNCAPPED, Rewards.apparentPerformance(BETA, ACTIVE_STAKE, POOL_STAKE, Ratio.of(3, 4)));
  }

  /**
   * The {@code sigma == 0} guard wins over the {@code d}-cap: a stakeless pool is {@code 0} even at
   * {@code d ≥ 0.8} (mkApparentPerformance evaluates {@code sigma == 0 ⇒ 0} first). Preserves the
   * zero-stake invariant #56 relies on.
   */
  @Test
  void zeroPoolStakeIsZeroEvenAtOrAboveTheCap() {
    assertEquals(Ratio.ZERO, Rewards.apparentPerformance(BETA, ACTIVE_STAKE, 0, Ratio.of(4, 5)));
    assertEquals(Ratio.ZERO, Rewards.apparentPerformance(BETA, ACTIVE_STAKE, 0, Ratio.ONE));
  }
}
