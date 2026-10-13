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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Defect C26: at an active-slot coefficient of one the leader check succeeds for every VRF value,
 * whatever the stake, including a stake of zero.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3} (the revision bean follows), {@code
 * libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:380-388}:
 *
 * <pre>{@code
 * checkLeaderNatValue bn σ f =
 *   if activeSlotVal f == maxBound
 *     then ... True
 *     else case taylorExpCmp 3 recip_q x of
 * }</pre>
 *
 * The first branch does not read {@code σ}: {@code ln (1 − f)} is not defined at {@code f = 1}, and
 * the ledger lets the check always succeed there. The tag the relays run, {@code
 * cardano-ledger-conway-1.22.1.0}, has the same branch at {@code
 * libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/BHeader.hs:375-383}.
 *
 * <p>This is the rule of the leader <em>value</em> only, for a pool that is in the stake
 * distribution. A registered pool whose delegators hold nothing is in it with a stake of zero
 * ({@code calculatePoolDistr'} keeps every pool with a delegator, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs:471-482}). Whether the issuer is
 * in the distribution at all is a separate rule that precedes this one ({@code VRFKeyUnknown},
 * {@code libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/Rules/Overlay.hs:203-206}), holds
 * at every coefficient, and is tested in {@code HeaderValidatorAbsentIssuerTest}.
 */
final class LeaderElectionFullCoefficientTest {

  /** The smallest, a middle and the largest leader value of a 256-bit hash. */
  private static final List<BigInteger> LEADER_VALUES =
      List.of(
          BigInteger.ZERO,
          BigInteger.TWO.pow(200),
          LeaderElection.CERT_NAT_MAX.subtract(BigInteger.ONE));

  /**
   * The defect: with {@code f = 1} a pool of zero stake leads on every leader value ({@code
   * BlockHeader.hs:381-388}, the {@code activeSlotVal f == maxBound} branch returns {@code True}
   * before {@code σ} is used).
   */
  @Test
  void aZeroStakePoolLeadsOnEveryLeaderValueAtACoefficientOfOne() {
    for (BigInteger value : LEADER_VALUES) {
      assertTrue(
          LeaderElection.isLeader(value, Ratio.ZERO, Ratio.ONE),
          "f = 1 leads without reading sigma, leader value " + value);
    }
  }

  /**
   * The diagnostic threshold follows the verdict at the same corner: a check that always succeeds
   * is a probability of one, so the two never disagree ({@code BlockHeader.hs:381-388}).
   */
  @Test
  void theMaterialisedThresholdIsOneAtACoefficientOfOneWithZeroStake() {
    assertEquals(
        0, LeaderElection.leaderProbability(Ratio.ZERO, Ratio.ONE).compareTo(FixedPoint.ONE));
  }

  /**
   * The valid neighbour: below a coefficient of one a pool of zero stake never leads. There {@code
   * x = negate (0 * c) = 0}, the first Taylor sum is {@code 1}, and {@code recip_q >= 1} is {@code
   * ABOVE} ({@code BlockHeader.hs:389-392}, {@code :400}; {@code taylorExpCmp}, {@code
   * libs/non-integral/src/Cardano/Ledger/NonIntegral.hs:196-209}; the ledger's own property is
   * "With a stake of 0, cannot lead", {@code
   * eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:153-155}).
   */
  @Test
  void aZeroStakePoolNeverLeadsBelowACoefficientOfOne() {
    for (Ratio f : List.of(Ratio.of(1, 20), Ratio.of(1, 2), Ratio.of(19, 20))) {
      for (BigInteger value : LEADER_VALUES) {
        assertFalse(
            LeaderElection.isLeader(value, Ratio.ZERO, f),
            "sigma = 0 never leads at f = " + f + ", leader value " + value);
      }
      assertEquals(0, LeaderElection.leaderProbability(Ratio.ZERO, f).compareTo(FixedPoint.ZERO));
    }
  }
}
