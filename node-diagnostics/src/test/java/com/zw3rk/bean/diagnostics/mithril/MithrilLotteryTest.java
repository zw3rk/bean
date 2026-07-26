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
package com.zw3rk.bean.diagnostics.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigInteger;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * {@link MithrilLottery} — the STM eligibility check. Validation ports mithril-stm's own {@code
 * eligibility.rs} proptests:
 *
 * <ul>
 *   <li>{@code is_lottery_won_check_precision_against_trivial_implementation} — the Taylor port
 *       must agree with an INDEPENDENT trivial implementation ({@code p < 1 − (1 − phi_f)^w}
 *       computed directly with {@code Math.pow} + exact rational compare) across the stake/phi_f
 *       range;
 *   <li>{@code taylor_comparison_breaks_early} — {@code taylorComparison(1000, exp(x) ∓ 2e-10, x)}
 *       decides true/false correctly.
 * </ul>
 */
final class MithrilLotteryTest {

  private static final BigInteger EV_MAX = BigInteger.TWO.pow(512);

  /**
   * Upstream {@code trivial_is_lottery_won}: the direct comparison {@code p < 1 − (1 − phi_f)^w}
   * with {@code p = ev/ev_max} as an exact rational and the RHS computed with {@code Math.pow}. An
   * independent path from {@link MithrilLottery#isWon} (Taylor over {@code exp}), so agreement
   * validates the port.
   */
  private static boolean trivialIsWon(double phiF, byte[] ev, long stake, long totalStake) {
    Ratio p = new Ratio(MithrilLottery.evToBigInteger(ev), EV_MAX);
    double w = (double) stake / (double) totalStake;
    Ratio phi = Ratio.fromDouble(1.0 - Math.pow(1.0 - phiF, w));
    return p.compareTo(phi) < 0;
  }

  @Test
  void taylorPortAgreesWithTrivialImplementation() {
    Random rng = new Random(0xBEA1L); // fixed seed → deterministic
    for (int i = 0; i < 2000; i++) {
      double phiF = 0.01 + rng.nextDouble() * 0.49; // 0.01 .. 0.5 (upstream range)
      long totalStake = 100_000_000L + (long) (rng.nextDouble() * 900_000_000L);
      long stake = 1_000_000L + (long) (rng.nextDouble() * 49_000_000L);
      byte[] ev = new byte[64];
      rng.nextBytes(ev);
      assertEquals(
          trivialIsWon(phiF, ev, stake, totalStake),
          MithrilLottery.isWon(phiF, ev, stake, totalStake),
          "Taylor port must match the trivial implementation (phiF="
              + phiF
              + ", stake="
              + stake
              + "/"
              + totalStake
              + ")");
    }
  }

  @Test
  void taylorComparisonBreaksEarly() {
    // For x in (-0.9, 0.9): exp(x) − 2e-10 < exp(x) < exp(x) + 2e-10, so the comparison decides
    // true / false respectively (the early-stop error term resolves it).
    for (double x = -0.9; x <= 0.9; x += 0.1) {
      double exp = Math.exp(x);
      assertTrue(
          MithrilLottery.taylorComparison(
              1000, Ratio.fromDouble(exp - 2e-10), Ratio.fromDouble(x)),
          "exp(x) − 2e-10 < exp(x) for x=" + x);
      assertFalse(
          MithrilLottery.taylorComparison(
              1000, Ratio.fromDouble(exp + 2e-10), Ratio.fromDouble(x)),
          "exp(x) + 2e-10 > exp(x) for x=" + x);
    }
  }

  @Test
  void phiFOneAlwaysWins() {
    byte[] maxEv = new byte[64];
    java.util.Arrays.fill(maxEv, (byte) 0xFF); // p ≈ 1, would lose for any phi_f < 1
    assertTrue(
        MithrilLottery.isWon(1.0, maxEv, 1, 1_000_000_000L), "phi_f == 1 ⇒ always won");
  }

  @Test
  void zeroEvAlwaysWinsForPositivePhi() {
    byte[] zeroEv = new byte[64]; // p = 0 < 1 − (1 − phi_f)^w for any phi_f > 0
    assertTrue(MithrilLottery.isWon(0.2, zeroEv, 1_000_000L, 1_000_000_000L));
    assertEquals(
        trivialIsWon(0.2, zeroEv, 1_000_000L, 1_000_000_000L),
        MithrilLottery.isWon(0.2, zeroEv, 1_000_000L, 1_000_000_000L));
  }
}
