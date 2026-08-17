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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.FixedPoint;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link LeiosSortition}: the non-persistent voter Poisson sortition ({@code
 * voter_check}) and the signature→probability mapping ({@code sig_to_rational}), ported from
 * ouroboros-leios {@code crypto-benchmarks.rs/src/sortition.rs}.
 */
final class LeiosSortitionTest {

  private static FixedPoint r(int num, int den) {
    return FixedPoint.ofRational(BigInteger.valueOf(num), BigInteger.valueOf(den));
  }

  private static byte[] sig(int seed) {
    byte[] b = new byte[48];
    for (int i = 0; i < 48; i++) {
      b[i] = (byte) (seed * 31 + i);
    }
    return b;
  }

  /**
   * A-MED-13 — the denominator is <b>pinned</b> at 125, not repaired to {@code 2^127}. The reference
   * {@code sig_to_rational} writes {@code 2u128 ^ 127u128}, and Rust {@code ^} is bitwise XOR, so
   * upstream divides by {@code 2 XOR 127} = 125. It is almost certainly a typo for {@code
   * 2u128.pow(127)}, but it is the value the live prototype uses to decide non-persistent voter
   * eligibility: "fixing" it here would make bean disagree with the network about who is on the
   * committee. The assertion below is what makes such a well-meant repair fail loudly; it may only
   * change in lockstep with an upstream fix.
   */
  @Test
  void denominatorReplicatesTheUpstreamXorLiteral() {
    // The reference's `2u128 ^ 127u128` is XOR (= 125), not 2^127 — replicated + flagged.
    assertEquals(125, LeiosSortition.SIG_RATIONAL_DENOM.intValueExact());
    assertTrue(
        LeiosSortition.SIG_RATIONAL_DENOM.compareTo(BigInteger.TWO.pow(127)) != 0,
        "the denominator must NOT be 2^127 while upstream computes 2 XOR 127");
  }

  @Test
  void sigToRationalIsInTheUnitIntervalAndDeterministic() {
    FixedPoint p = LeiosSortition.sigToRational(sig(1));
    assertTrue(p.compareTo(FixedPoint.ZERO) >= 0, "p ≥ 0");
    assertTrue(p.compareTo(FixedPoint.ONE) < 0, "p < 1");
    assertEquals(0, p.compareTo(LeiosSortition.sigToRational(sig(1))), "deterministic");
  }

  @Test
  void zeroStakeNeverWinsASeat() {
    // x = votes·0 = 0 ⇒ v = p/e^0 = p < 1 = acc ⇒ 0 seats, for any probability.
    assertEquals(0, LeiosSortition.voterCheck(100, FixedPoint.ZERO, r(1, 2)));
    assertFalse(LeiosSortition.isEligible(100, FixedPoint.ZERO, sig(2)));
  }

  @Test
  void modestStakeWinsOneSeat() {
    // votes=10, s=0.1 ⇒ x=1; p=0.5 ⇒ v=0.5·e ≈ 1.359 > 1 ⇒ i=1, acc=1+1=2 ≥ v ⇒ 1 seat.
    int seats = LeiosSortition.voterCheck(10, r(1, 10), r(1, 2));
    assertEquals(1, seats);
  }

  @Test
  void largeStakeWinsMultipleSeats() {
    // votes=10, s=0.8 ⇒ x=8 (e^{-8} is representable in 34-dp fixed point); p just under 1 ⇒ the
    // Poisson CDF needs many terms to reach p, so the pool wins several seats (count capped at i>10).
    int seats = LeiosSortition.voterCheck(10, r(4, 5), r(124, 125));
    assertTrue(seats >= 2, "large stake + high probability wins multiple seats, got " + seats);
  }

  @Test
  void seatsAreMonotoneInStake() {
    FixedPoint p = r(3, 4);
    int small = LeiosSortition.voterCheck(50, r(1, 100), p);
    int big = LeiosSortition.voterCheck(50, r(1, 2), p);
    assertTrue(big >= small, "more stake never wins fewer seats");
  }
}
