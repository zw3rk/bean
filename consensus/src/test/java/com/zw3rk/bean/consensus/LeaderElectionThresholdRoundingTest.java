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
import org.junit.jupiter.api.Test;

/**
 * Defect C15: the exponent of the leader threshold is the <em>negated floored product</em> {@code
 * −(σ·c)}, not the floored product of the negated stake {@code (−σ)·c}.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:400} (inside {@code
 * checkLeaderNatValue}, {@code :380-402}):
 *
 * <pre>{@code x = -fromRational σ * c}</pre>
 *
 * Prefix minus has precedence 6 and {@code *} has precedence 7 (Haskell 2010 §3.4; the package is
 * {@code default-language: Haskell2010} with no {@code LexicalNegation}), so this is {@code negate
 * (fromRational σ * c)}. {@code Data.Fixed} multiplies with {@code div}, which floors, and {@code c
 * = ln (1 − f)} is negative: the floor of the negative product, negated, is one unit in the last
 * place <em>above</em> the floor of the positive product whenever the product is not a multiple of
 * {@code 10^34}. The tag the relays run, {@code cardano-ledger-conway-1.22.1.0}, has the same line
 * at {@code libs/cardano-protocol-tpraos/src/Cardano/Protocol/TPraos/BHeader.hs:395}.
 *
 * <p>The inputs are built by hand for mainnet's {@code f = 1/20} and a stake of {@code σ = 1/1000}:
 *
 * <ul>
 *   <li>{@code c} raw is {@code −512932943875505334261962382072846};
 *   <li>{@code σ·c} is {@code −512932943875505334261962382072.846} units, so the ledger's {@code x}
 *       raw is {@code 512932943875505334261962382073} and the negate-first order gives {@code
 *       …072};
 *   <li>{@code taylorExpCmp 3 recip_q x} then separates the two at exactly one value of {@code
 *       recip_q}, raw {@code 10000512946099110675129211999024013}: {@code BELOW} (a leader) for the
 *       ledger's {@code x}, {@code ABOVE} for the smaller one;
 *   <li>{@code recip_q = fromRational (2^256 / (2^256 − leaderValue))} takes that value for every
 *       leader value in {@code [BAND_LO, BAND_HI]}.
 * </ul>
 *
 * The same four leader values were run through the unmodified {@code Cardano.Ledger.NonIntegral} of
 * both revisions under GHC: leader, leader, leader, not a leader, in the order {@code BAND_LO − 1},
 * {@code BAND_LO}, {@code BAND_HI}, {@code BAND_HI + 1}.
 */
final class LeaderElectionThresholdRoundingTest {

  private static final Ratio F = Ratio.of(1, 20);
  private static final Ratio SIGMA = Ratio.of(1, 1000);

  /** The smallest leader value whose {@code recip_q} raw is {@code …024013}. */
  private static final BigInteger BAND_LO =
      new BigInteger("00035c895f38dbf790b5d2d04dffd58de0034489de97f923090e25a9f08ecfbf", 16);

  /** The largest leader value whose {@code recip_q} raw is {@code …024013}. */
  private static final BigInteger BAND_HI =
      new BigInteger("00035c895f38dbf790b5d2d04e005a769eff1e0a5310f4bb9d5aa111c0c53e5b", 16);

  private static final BigInteger RECIP_Q_IN_BAND =
      new BigInteger("10000512946099110675129211999024013");

  private static BigInteger recipQRaw(BigInteger leaderValue) {
    return FixedPoint.ofRational(
            LeaderElection.CERT_NAT_MAX, LeaderElection.CERT_NAT_MAX.subtract(leaderValue))
        .raw();
  }

  /**
   * The defect: a leader value in the last unit below the ledger's threshold is a leader ({@code
   * BlockHeader.hs:400}, {@code x = negate (fromRational σ * c)}). With the stake negated before
   * the floored multiplication, {@code x} is one unit smaller and these values are refused.
   */
  @Test
  void aLeaderValueInTheLastUnitBelowTheThresholdLeads() {
    assertTrue(
        LeaderElection.isLeader(BAND_LO, SIGMA, F),
        "the smallest leader value of the band is below e^x for x = -(sigma*c)");
    assertTrue(
        LeaderElection.isLeader(BAND_HI, SIGMA, F),
        "the largest leader value of the band is below e^x for x = -(sigma*c)");
  }

  /**
   * The valid neighbours, which both orders of the negation decide alike ({@code
   * BlockHeader.hs:389-392}: {@code BELOW} leads, {@code ABOVE} does not): one leader value below
   * the band still leads, one above it still does not.
   */
  @Test
  void theLeaderValuesNextToThatBandKeepTheirVerdicts() {
    assertTrue(
        LeaderElection.isLeader(BAND_LO.subtract(BigInteger.ONE), SIGMA, F),
        "one below the band: recip_q is one unit smaller, a leader either way");
    assertFalse(
        LeaderElection.isLeader(BAND_HI.add(BigInteger.ONE), SIGMA, F),
        "one above the band: recip_q is one unit larger, at the threshold, not a leader");
  }

  /**
   * The hand-built inputs are the ledger's own numbers: {@code c = ln (1 − f)} ({@code
   * BaseTypes.hs:742-762}, {@code activeSlotLog}) and {@code recip_q} ({@code
   * BlockHeader.hs:396-399}) take the raw values the class comment derives the band from.
   */
  @Test
  void theBandIsBuiltFromTheLedgersNumbers() {
    FixedPoint c =
        NonIntegral.ln(
            FixedPoint.ONE.subtract(FixedPoint.ofRational(F.numerator(), F.denominator())));
    assertEquals(new BigInteger("-512932943875505334261962382072846"), c.raw(), "c = ln(1 - f)");
    FixedPoint sigma = FixedPoint.ofRational(SIGMA.numerator(), SIGMA.denominator());
    assertEquals(
        new BigInteger("512932943875505334261962382073"),
        sigma.multiply(c).negate().raw(),
        "x = negate (sigma * c): the floored negative product, negated");
    assertEquals(
        RECIP_Q_IN_BAND.subtract(BigInteger.ONE), recipQRaw(BAND_LO.subtract(BigInteger.ONE)));
    assertEquals(RECIP_Q_IN_BAND, recipQRaw(BAND_LO));
    assertEquals(RECIP_Q_IN_BAND, recipQRaw(BAND_HI));
    assertEquals(RECIP_Q_IN_BAND.add(BigInteger.ONE), recipQRaw(BAND_HI.add(BigInteger.ONE)));
  }

  /**
   * Additional fractional-stake boundary pairs from Amaru PR #1577's Cardano reference package
   * oracle corpus.
   * Source: pragma-org/amaru commit bac7f87f00956342a1d76b7c1ae96c9c4ccf8fb6,
   * crates/amaru-ouroboros/tests/data/leader-thresholds.tsv (Apache-2.0).
   */
  @Test
  void fractionalStakeBoundaryPairsMatchTheNodeOracle() {
    Ratio f = Ratio.of(1, 20);
    BigInteger oneThirdLastLeader =
        new BigInteger(
            "1962956998846591905535085628410160294139768371758753777856225283307809972526");
    assertTrue(LeaderElection.isLeader(oneThirdLastLeader, Ratio.of(1, 3), f));
    assertFalse(LeaderElection.isLeader(oneThirdLastLeader.add(BigInteger.ONE), Ratio.of(1, 3), f));

    BigInteger oneTenBillionthLastLeader =
        new BigInteger("593935772098394887207552216345326808414000023371482969336596720077");
    Ratio oneTenBillionth = Ratio.of(1, 10_000_000_000L);
    assertTrue(LeaderElection.isLeader(oneTenBillionthLastLeader, oneTenBillionth, f));
    assertFalse(
        LeaderElection.isLeader(oneTenBillionthLastLeader.add(BigInteger.ONE), oneTenBillionth, f));
  }
}
