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

import java.math.BigInteger;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;

/**
 * Property laws for the Praos leadership threshold {@code p = 1 − (1 − f)^σ}, exercised across the
 * whole input space rather than at hand-picked points. These pin the monotonicities the threshold
 * must obey and the boundary guards — including the {@code σ = 0} corner, where the order of the
 * two shortcuts decides the verdict: below {@code f = 1} a zero stake never leads, at {@code f = 1}
 * the ledger's check succeeds whatever the stake ({@code checkLeaderNatValue}, cardano-ledger
 * {@code a8202cd7f3} {@code
 * libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:381-388}; defect C26). The
 * ledger's own property, "With a stake of 0, cannot lead", draws {@code f} below one ({@code
 * eras/shelley/test-suite/test/Test/Cardano/Ledger/Shelley/UnitTests.hs:153-155}).
 */
class LeaderElectionProperties {

  /** Leader values range uniformly over {@code [0, 2^256)} — a 32-byte Blake2b digest. */
  @Provide
  Arbitrary<BigInteger> leaderValues() {
    return Arbitraries.bytes().array(byte[].class).ofSize(32).map(b -> new BigInteger(1, b));
  }

  /** A zero-stake pool never leads — for ANY leader value and ANY coefficient below one. */
  @Property
  boolean zeroStakeNeverLeads(
      @ForAll("leaderValues") BigInteger value, @ForAll @IntRange(min = 1, max = 19) int fNum) {
    return !LeaderElection.isLeader(value, Ratio.ZERO, Ratio.of(fNum, 20));
  }

  /** With f = 1 the ledger's check succeeds without reading σ, so a zero-stake pool leads too. */
  @Property
  boolean fullCoefficientLeadsEvenWithZeroStake(@ForAll("leaderValues") BigInteger value) {
    return LeaderElection.isLeader(value, Ratio.ZERO, Ratio.ONE);
  }

  /** With f = 1 and any positive stake the probability is 1, so the pool always leads. */
  @Property
  boolean fullCoefficientWithStakeAlwaysLeads(
      @ForAll("leaderValues") BigInteger value, @ForAll @IntRange(min = 1, max = 1000) int sNum) {
    return LeaderElection.isLeader(value, Ratio.of(sNum, 1000), Ratio.ONE);
  }

  /** With f = 0 the probability is 0 (1 − (1 − 0)^σ = 0), so no pool ever leads. */
  @Property
  boolean zeroCoefficientNeverLeads(
      @ForAll("leaderValues") BigInteger value, @ForAll @IntRange(min = 1, max = 1000) int sNum) {
    return !LeaderElection.isLeader(value, Ratio.of(sNum, 1000), Ratio.ZERO);
  }

  /**
   * The decision is monotone in the leader value: a smaller value is at least as likely to lead
   * (the condition is {@code value/2^256 < threshold}). So if the larger of two values leads, the
   * smaller must too.
   */
  @Property(tries = 300)
  boolean smallerLeaderValueLeadsAtLeastAsOften(
      @ForAll("leaderValues") BigInteger a,
      @ForAll("leaderValues") BigInteger b,
      @ForAll @IntRange(min = 1, max = 19) int fNum,
      @ForAll @IntRange(min = 1, max = 1000) int sNum) {
    BigInteger lo = a.min(b);
    BigInteger hi = a.max(b);
    Ratio f = Ratio.of(fNum, 20);
    Ratio sigma = Ratio.of(sNum, 1000);
    return !LeaderElection.isLeader(hi, sigma, f) || LeaderElection.isLeader(lo, sigma, f);
  }

  /**
   * The decision is monotone in stake: the threshold {@code 1 − (1 − f)^σ} increases with σ, so a
   * larger stake is at least as likely to lead. If the smaller of two stakes leads, the larger must
   * too.
   */
  @Property(tries = 300)
  boolean moreStakeLeadsAtLeastAsOften(
      @ForAll("leaderValues") BigInteger value,
      @ForAll @IntRange(min = 1, max = 19) int fNum,
      @ForAll @IntRange(min = 1, max = 1000) int s1,
      @ForAll @IntRange(min = 1, max = 1000) int s2) {
    int lo = Math.min(s1, s2);
    int hi = Math.max(s1, s2);
    Ratio f = Ratio.of(fNum, 20);
    return !LeaderElection.isLeader(value, Ratio.of(lo, 1000), f)
        || LeaderElection.isLeader(value, Ratio.of(hi, 1000), f);
  }
}
