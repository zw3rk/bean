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

import com.zw3rk.bean.consensus.FixedPoint;
import com.zw3rk.bean.consensus.NonIntegral;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Leios <b>non-persistent voter sortition</b> (CIP-0164 §4; ouroboros-leios {@code
 * crypto-benchmarks.rs/src/sortition.rs}). A pool not in the Fait-Accompli persistent set may still
 * vote if its <em>eligibility signature</em> {@code sigma_eid} wins the lottery: the signature is
 * mapped to a probability {@code p ∈ [0,1)}, and a Poisson check against the pool's non-persistent
 * stake fraction {@code s} and the committee size yields the number of seats it won (0 = not
 * selected). This is the same shape as Praos leader election ({@link
 * com.zw3rk.bean.consensus.LeaderElection}), so it reuses bean's {@link FixedPoint} + {@link
 * NonIntegral#exp} rational math rather than re-deriving the series.
 *
 * <p>The committee is verified by re-running this check on each named non-persistent signer's
 * {@code sigma_eid}; a certificate signer that does not pass sortition is invalid.
 *
 * <p><b>PIN-AT-BUILD — suspected upstream bug.</b> {@link #sigToRational} replicates the
 * reference's denominator {@code 2u128 ^ 127u128}. In Rust {@code ^} is bitwise <b>XOR</b>, not
 * exponentiation, so that literal is {@code 2 XOR 127 = 125}, not {@code 2^127} — almost certainly
 * a typo for {@code 2u128.pow(127)} (a sortition denominator of 125 gives only 125 discrete
 * probabilities). We follow upstream byte-for-byte (denominator 125) so bean's sortition decisions
 * match the live prototype, and flag it; re-pin to {@code 2^127} if/when upstream fixes it. See
 * {@code lode/research/leios/bls-vote.md}.
 */
public final class LeiosSortition {

  private LeiosSortition() {}

  /**
   * The reference denominator from {@code sig_to_rational}: the literal {@code 2u128 ^ 127u128}
   * evaluates to {@code 2 XOR 127} = <b>125</b> (see the class note — a suspected upstream typo for
   * {@code 2^127}).
   *
   * <p><b>Do not "correct" this to {@code 2^127}.</b> The value is deliberately pinned to what
   * upstream computes, because it decides non-persistent voter eligibility and any divergence makes
   * bean disagree with the network about who is on the committee. It was previously written as the
   * Java expression {@code BigInteger.valueOf(2 ^ 127)} — which is Java's XOR too, so it happened to
   * give the same 125 — but that reads like exponentiation and invites exactly the well-meant repair
   * that would fork bean off the live prototype. It is spelled out as a literal instead, with the
   * upstream form quoted above, and pinned by a test (A-MED-13). Change it only in lockstep with an
   * upstream fix.
   */
  static final BigInteger SIG_RATIONAL_DENOM = BigInteger.valueOf(125);

  /**
   * Map an eligibility signature to a probability {@code p ∈ [0,1)}: {@code (SHA256(sigma_eid) mod
   * D) / D} where {@code D} is {@link #SIG_RATIONAL_DENOM} (reference {@code sig_to_rational}). The
   * signature is the 48-byte compressed G1 point.
   */
  public static FixedPoint sigToRational(byte[] sigmaEid) {
    BigInteger numer = new BigInteger(1, sha256(sigmaEid));
    return FixedPoint.ofRational(numer.mod(SIG_RATIONAL_DENOM), SIG_RATIONAL_DENOM);
  }

  /**
   * The number of committee seats a pool wins (reference {@code voter_check}): with {@code x =
   * votes · s}, accumulate the Poisson CDF {@code e^{-x} Σ xⁱ/i!} and return the first {@code i}
   * whose cumulative mass reaches {@code p} (capped at 10, and at the committee size). Zero means
   * not selected.
   *
   * @param votes the committee size (target number of voters)
   * @param s this pool's fraction of the non-persistent stake
   * @param p the sortition probability from {@link #sigToRational}
   */
  public static int voterCheck(int votes, FixedPoint s, FixedPoint p) {
    FixedPoint x = FixedPoint.ofInteger(votes).multiply(s);
    FixedPoint v = p.divide(NonIntegral.exp(x.negate())); // p / e^{-x}
    int i = 0;
    FixedPoint prev = FixedPoint.ONE;
    FixedPoint acc = FixedPoint.ONE;
    while (true) {
      if (v.compareTo(acc) <= 0 || i > 10) {
        return i;
      }
      i++;
      if (i == votes) {
        return i;
      }
      FixedPoint term = prev.multiply(x).divide(FixedPoint.ofInteger(i));
      acc = acc.add(term);
      prev = term;
    }
  }

  /**
   * Whether a non-persistent pool is an eligible committee voter: {@code voterCheck(votes,
   * stakeFraction, sigToRational(sigma_eid)) > 0}. {@code stakeFraction} is the pool's share of the
   * non-persistent stake (the Fait-Accompli {@code rho}-normalised stake).
   */
  public static boolean isEligible(int votes, FixedPoint stakeFraction, byte[] sigmaEid) {
    return voterCheck(votes, stakeFraction, sigToRational(sigmaEid)) > 0;
  }

  private static byte[] sha256(byte[] in) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(in);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e); // JDK guarantees it
    }
  }
}
