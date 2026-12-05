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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * The Praos leader check gains a range guard: a value outside {@code [0, 2^256)} is not a Blake2b
 * leader hash and must not lead, instead of dividing by zero (at the maximum) or judging a
 * negative denominator. Every production caller passes {@link LeaderElection#leaderValue} output,
 * which is always in range, so the live path is unchanged; the guard only closes the holes the
 * historical verifier's wider certificate range would otherwise fall through.
 */
final class LeaderElectionRangeGuardTest {

  private static final Ratio SIGMA = Ratio.ONE;
  private static final Ratio F = Ratio.of(1, 2);

  @Test
  void valuesOutsideTheCertificateRangeDoNotLead() {
    assertFalse(LeaderElection.isLeader(LeaderElection.CERT_NAT_MAX, SIGMA, F));
    assertFalse(LeaderElection.isLeader(LeaderElection.CERT_NAT_MAX.add(BigInteger.ONE), SIGMA, F));
    assertFalse(LeaderElection.isLeader(BigInteger.valueOf(-1), SIGMA, F));
  }

  @Test
  void inRangeValuesJudgeExactlyAsBefore() {
    BigInteger half = LeaderElection.CERT_NAT_MAX.shiftRight(1);
    BigInteger margin = BigInteger.TWO.pow(200);
    assertTrue(
        LeaderElection.isLeader(half.subtract(margin), SIGMA, F),
        "clearly below the threshold still leads");
    assertFalse(
        LeaderElection.isLeader(half.add(margin), SIGMA, F),
        "clearly above the threshold still does not lead");
    assertTrue(LeaderElection.isLeader(BigInteger.ZERO, SIGMA, F), "zero still leads");
    assertFalse(
        LeaderElection.isLeader(LeaderElection.CERT_NAT_MAX.subtract(BigInteger.ONE), SIGMA, F),
        "the maximum value still does not lead");
  }
}
