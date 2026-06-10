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
package com.zw3rk.bean.consensus;
import com.zw3rk.bean.ledger.conway.Ratio;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/** Praos leader-election: VRF input/leader-value derivation and the stake-threshold decision. */
final class LeaderElectionTest {

  private static byte[] filled(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  @Test
  void vrfInputAndLeaderValueAreDeterministic() {
    byte[] nonce = filled(1, 32);
    assertArrayEquals(LeaderElection.vrfInput(42, nonce), LeaderElection.vrfInput(42, nonce));
    assertEquals(32, LeaderElection.vrfInput(42, nonce).length);
    assertFalse(
        java.util.Arrays.equals(
            LeaderElection.vrfInput(42, nonce), LeaderElection.vrfInput(43, nonce)),
        "different slots give different inputs");

    byte[] output = filled(7, 64);
    BigInteger value = LeaderElection.leaderValue(output);
    assertEquals(value, LeaderElection.leaderValue(output));
    assertTrue(value.signum() >= 0 && value.bitLength() <= 256, "an unsigned 256-bit value");
  }

  @Test
  void boundaryCoefficients() {
    assertTrue(
        LeaderElection.isLeader(BigInteger.TWO.pow(200), Ratio.of(1, 2), Ratio.ONE),
        "f = 1 always leads");
    assertFalse(
        LeaderElection.isLeader(BigInteger.ZERO, Ratio.ZERO, Ratio.of(1, 2)),
        "zero stake never leads");
    // The degenerate corner where both shortcuts apply: p = 1 − (1 − f)^σ = 0 at σ = 0 for ANY f,
    // so a zero-stake pool must not lead even at f = 1. The σ ≤ 0 guard must win over f ≥ 1.
    assertFalse(
        LeaderElection.isLeader(BigInteger.ZERO, Ratio.ZERO, Ratio.ONE),
        "zero stake never leads, even at f = 1");
  }

  @Test
  void thresholdForHalfCoefficientAndFullStake() {
    // f = 1/2, σ = 1  =>  threshold = 1 - (1 - 1/2)^1 = 1/2  =>  lead iff leaderValue < 2^255.
    Ratio f = Ratio.of(1, 2);
    Ratio sigma = Ratio.of(1, 1);
    BigInteger half = BigInteger.TWO.pow(255);
    BigInteger margin = BigInteger.TWO.pow(240); // well outside the comparison's error band
    assertTrue(
        LeaderElection.isLeader(half.subtract(margin), sigma, f), "clearly below threshold leads");
    assertFalse(
        LeaderElection.isLeader(half.add(margin), sigma, f),
        "clearly above threshold does not lead");
  }


  @Test
  void moreStakeLeadsMoreOften() {
    // value at 0.2 of the range, f = 1/2:
    //   σ = 1    => threshold 0.5  => 0.2 < 0.5  => leads
    //   σ = 1/10 => threshold 1-(1/2)^0.1 ≈ 0.067 => 0.2 > 0.067 => does not lead
    Ratio f = Ratio.of(1, 2);
    BigInteger value = LeaderElection.CERT_NAT_MAX.divide(BigInteger.valueOf(5));
    assertTrue(LeaderElection.isLeader(value, Ratio.of(1, 1), f), "high stake leads");
    assertFalse(LeaderElection.isLeader(value, Ratio.of(1, 10), f), "low stake does not lead");
  }
}
