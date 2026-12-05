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

import java.math.BigDecimal;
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
    // The degenerate corner where both shortcuts apply. ln(1 − f) is not defined at f = 1, and the
    // ledger lets the check succeed there without reading σ (checkLeaderNatValue, cardano-ledger
    // a8202cd7f3 libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:381-388), so the
    // f ≥ 1 shortcut wins over σ ≤ 0 (defect C26). This is the verdict for a pool that is in the
    // stake distribution with a stake of zero; an issuer that is not in it is refused by the
    // lookup, not here (HeaderValidatorAbsentIssuerTest).
    assertTrue(
        LeaderElection.isLeader(BigInteger.ZERO, Ratio.ZERO, Ratio.ONE),
        "f = 1 leads whatever the stake, zero included");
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
  void tpraosUsesTheFull512BitLeaderCertificateRange() {
    Ratio f = Ratio.of(1, 2);
    Ratio sigma = Ratio.ONE;
    BigInteger half = LeaderElection.TPRAOS_CERT_NAT_MAX.shiftRight(1);
    BigInteger margin = BigInteger.TWO.pow(450);
    assertTrue(
        LeaderElection.isLeader(
            half.subtract(margin), sigma, f, LeaderElection.TPRAOS_CERT_NAT_MAX),
        "TPraos value clearly below the 512-bit threshold leads");
    assertFalse(
        LeaderElection.isLeader(
            half.add(margin), sigma, f, LeaderElection.TPRAOS_CERT_NAT_MAX),
        "TPraos value clearly above the 512-bit threshold does not lead");
    assertFalse(
        LeaderElection.isLeader(
            LeaderElection.TPRAOS_CERT_NAT_MAX,
            sigma,
            f,
            LeaderElection.TPRAOS_CERT_NAT_MAX),
        "certificate value must stay below its exclusive maximum");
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

  // ── #156 Gate 2: leaderProbability (the monitor would-be-reject log's materialised threshold) ──

  @Test
  void leaderProbabilityIsHalfForTheHalfCoefficientFullStakeCase() {
    // Mirrors thresholdForHalfCoefficientAndFullStake: f = 1/2, σ = 1 => p = 1 - (1-1/2)^1 = 1/2.
    // Not asserted bit-exact: unlike f=1/2 itself, this round-trips through ln/exp's iterative
    // (floor-rounded) approximations, so a few ULPs (1 ULP = 10⁻³⁴) of drift from the rational
    // 1/2 is expected and harmless — nowhere near the taylorExpCmp error band isLeader itself
    // tolerates.
    FixedPoint p = LeaderElection.leaderProbability(Ratio.of(1, 1), Ratio.of(1, 2));
    BigDecimal half = new BigDecimal(FixedPoint.SCALE.divide(BigInteger.TWO), 34);
    BigDecimal diff = new BigDecimal(p.raw(), 34).subtract(half).abs();
    assertTrue(diff.compareTo(new BigDecimal("0.0000000001")) < 0, "p ≈ 0.5, got " + p.raw());
  }

  @Test
  void leaderProbabilityAtZeroStakeFollowsTheVerdict() {
    // Mirrors isLeader's σ ≤ 0 shortcut (never leads) — the general formula agrees without needing
    // one: p = 1 - (1-f)^0 = 0.
    assertEquals(
        0, LeaderElection.leaderProbability(Ratio.ZERO, Ratio.of(1, 2)).compareTo(FixedPoint.ZERO));
    // At f = 1 the f ≥ 1 shortcut comes first, as in isLeader: the ledger's check succeeds there
    // whatever the stake (TPraos/BlockHeader.hs:381-388 at a8202cd7f3), so p = 1 (defect C26).
    assertEquals(
        0, LeaderElection.leaderProbability(Ratio.ZERO, Ratio.ONE).compareTo(FixedPoint.ONE));
  }

  @Test
  void leaderProbabilityIsOneWhenTheCoefficientIsOne() {
    // Mirrors isLeader's f ≥ 1 shortcut: (1-f)^σ = 0^σ = 0 for σ > 0, so p = 1.
    assertEquals(
        0, LeaderElection.leaderProbability(Ratio.of(1, 2), Ratio.ONE).compareTo(FixedPoint.ONE));
  }

  @Test
  void leaderProbabilityMatchesTheDocumentedSigma114Thresholds() {
    // Cross-checks Regression_114's own worked numbers for that pool (F = 9/10): the true σ =
    // 6/10 gives p ≈ 0.749; the under-counted σ = 1/10 gives p ≈ 0.206 — the exact band the #114
    // false-reject lived in.
    Ratio f = Ratio.of(9, 10);
    BigDecimal pTrue =
        new BigDecimal(LeaderElection.leaderProbability(Ratio.of(6, 10), f).raw(), 34);
    BigDecimal pUnder =
        new BigDecimal(LeaderElection.leaderProbability(Ratio.of(1, 10), f).raw(), 34);
    BigDecimal tolerance = new BigDecimal("0.001");
    assertTrue(
        pTrue.subtract(new BigDecimal("0.749")).abs().compareTo(tolerance) < 0,
        "true σ threshold ≈ 0.749, got " + pTrue);
    assertTrue(
        pUnder.subtract(new BigDecimal("0.206")).abs().compareTo(tolerance) < 0,
        "under-counted σ threshold ≈ 0.206, got " + pUnder);
  }

  @Test
  void leaderProbabilityAgreesWithIsLeaderAtTheBoundary() {
    // The number leaderProbability materialises must be the same one isLeader effectively compares
    // leaderValue/2^256 against: pick leader values just inside and just outside the threshold and
    // check the verdicts agree (never a lossy double on either side of this check).
    Ratio sigma = Ratio.of(1, 10);
    Ratio f = Ratio.of(1, 2);
    FixedPoint p = LeaderElection.leaderProbability(sigma, f);
    BigInteger atThreshold =
        p.raw().multiply(LeaderElection.CERT_NAT_MAX).divide(FixedPoint.SCALE);
    BigInteger margin = BigInteger.TWO.pow(200); // well outside the taylorExpCmp error band
    assertTrue(LeaderElection.isLeader(atThreshold.subtract(margin), sigma, f), "clearly below p");
    assertFalse(LeaderElection.isLeader(atThreshold.add(margin), sigma, f), "clearly above p");
  }
}
