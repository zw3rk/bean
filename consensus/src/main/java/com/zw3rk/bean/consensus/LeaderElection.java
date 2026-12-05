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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigInteger;

/**
 * Praos slot-leadership: turn a slot's VRF output into a leader value and decide whether a pool
 * with relative stake {@code σ} leads, given the active-slot coefficient {@code f}. (Conway/Praos —
 * placed with the Praos {@link com.zw3rk.bean.ledger.conway.Nonce} logic; a consensus module
 * is its eventual home.)
 *
 * <p>Per {@code ouroboros-consensus} {@code Praos/VRF.hs} and cardano-ledger {@code
 * checkLeaderNatValue}: the VRF input is {@code Blake2b256(word64BE(slot) ‖ epochNonce)}; the
 * leader value is {@code bytesToNatural(Blake2b256("L" ‖ vrfOutput))} over {@code certNatMax =
 * 2^256}; a pool leads iff {@code leaderValue / 2^256 < 1 − (1 − f)^σ}. That irrational threshold
 * is decided exactly as the ledger does — comparing {@code 1/(1−p) = certNatMax/(certNatMax −
 * leaderValue)} against {@code e^x} with {@code x = −(σ·ln(1−f))} via {@link
 * NonIntegral#taylorExpCmp}. The arithmetic runs in the ledger's exact {@link FixedPoint}
 * (Digits34) substrate — same scale, same floored rounding — so the leadership verdict agrees with
 * cardano-ledger {@code checkLeaderNatValue} bit-for-bit, even in the razor-thin boundary band
 * (review M-5).
 */
public final class LeaderElection {

  private LeaderElection() {}

  /** {@code certNatMax = 2^256} — the leader value ranges over a Blake2b-256 hash. */
  public static final BigInteger CERT_NAT_MAX = BigInteger.TWO.pow(256);

  /** TPraos leader certificates range over {@code 2^512} (the raw 64-byte VRF output). */
  public static final BigInteger TPRAOS_CERT_NAT_MAX = BigInteger.TWO.pow(512);

  /** Memoized {@code ln(1 - f)}: the VRF leadership check recomputes it per slot per pool. */
  private record CachedLnOneMinusF(Ratio f, FixedPoint c) {}

  private static volatile CachedLnOneMinusF cachedLnOneMinusF;

  /** {@code ln(1 - f)}, memoized on the exact rational (active-slot coefficients repeat). */
  private static FixedPoint lnOneMinusF(Ratio f) {
    CachedLnOneMinusF cached = cachedLnOneMinusF;
    if (cached != null && cached.f().equals(f)) {
      return cached.c();
    }
    FixedPoint c =
        NonIntegral.ln(
            FixedPoint.ONE.subtract(FixedPoint.ofRational(f.numerator(), f.denominator())));
    cachedLnOneMinusF = new CachedLnOneMinusF(f, c);
    return c;
  }

  /** {@code taylorExpCmp}'s error-bound multiplier (cardano-ledger uses 3). */
  private static final FixedPoint TAYLOR_BOUND = FixedPoint.ofInteger(3);

  private static final byte LEADER_TAG = (byte) 'L';

  /** The VRF input for {@code slot}: {@code Blake2b256(word64BE(slot) ‖ epochNonce)}. */
  public static byte[] vrfInput(long slot, byte[] epochNonce) {
    byte[] input = new byte[Long.BYTES + epochNonce.length];
    for (int i = 0; i < Long.BYTES; i++) {
      input[i] = (byte) (slot >>> ((Long.BYTES - 1 - i) * 8));
    }
    System.arraycopy(epochNonce, 0, input, Long.BYTES, epochNonce.length);
    return Blake2b.hash256(input);
  }

  /** The leader value: {@code bytesToNatural(Blake2b256("L" ‖ vrfOutput))}. */
  public static BigInteger leaderValue(byte[] vrfOutput) {
    byte[] tagged = new byte[1 + vrfOutput.length];
    tagged[0] = LEADER_TAG;
    System.arraycopy(vrfOutput, 0, tagged, 1, vrfOutput.length);
    return new BigInteger(1, Blake2b.hash256(tagged)); // unsigned 256-bit
  }

  /**
   * Whether a pool of relative stake {@code sigma} leads with this {@code leaderValue}, under
   * active-slot coefficient {@code f}. This is the ledger's {@code checkLeaderNatValue} and nothing
   * more: it judges a leader <em>value</em> for a pool that is in the stake distribution, not
   * whether the issuer is in the distribution at all.
   *
   * <p>At {@code f = 1} the logarithm {@code ln(1 − f)} is not defined, and the ledger lets the
   * check succeed for every leader value without reading {@code σ} ({@code if activeSlotVal f ==
   * maxBound then True}, cardano-ledger {@code a8202cd7f3} {@code
   * libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:381-388}), a stake of zero
   * included. The {@code f ≥ 1} shortcut therefore precedes the {@code σ ≤ 0} guard (defect C26).
   * Below one the leader probability is {@code p = 1 − (1 − f)^σ}, so a pool with a stake of zero
   * has {@code p = 0} and never leads: there {@code x = 0} and the ledger's comparison is {@code
   * ABOVE} for every leader value ({@code :389-392}, {@code :400}).
   *
   * <p>A caller that has to refuse an issuer <em>absent</em> from the distribution (upstream's
   * {@code VRFKeyUnknown}) does so itself, before it comes here: {@code σ = 0} is the stake of a
   * member with no stake, and it is not a refusal at {@code f = 1}. {@code HeaderValidator.verify}
   * takes that verdict as {@code issuerAbsent}.
   */
  public static boolean isLeader(BigInteger leaderValue, Ratio sigma, Ratio f) {
    return isLeader(leaderValue, sigma, f, CERT_NAT_MAX);
  }

  /**
   * The same exact ledger threshold check with the protocol's certificate value range. Praos uses
   * {@link #CERT_NAT_MAX}; TPraos uses {@link #TPRAOS_CERT_NAT_MAX} because its leader value is the
   * raw 64-byte VRF output rather than {@code Blake2b256("L" || output)}.
   */
  public static boolean isLeader(
      BigInteger leaderValue, Ratio sigma, Ratio f, BigInteger certNatMax) {
    if (leaderValue == null
        || sigma == null
        || f == null
        || certNatMax == null
        || certNatMax.signum() <= 0
        || leaderValue.signum() < 0
        || leaderValue.compareTo(certNatMax) >= 0) {
      return false;
    }
    if (f.compareTo(Ratio.ONE) >= 0) {
      return true;
    }
    if (sigma.compareTo(Ratio.ZERO) <= 0) {
      return false;
    }
    // c = ln(1 − f) < 0. Safe because f < 1 (enforced by the f ≥ 1 early return above).
    // x = −(σ·c) > 0 (σ > 0 enforced by the σ ≤ 0 early return above). The order matters: the
    // ledger writes `x = -fromRational σ * c` (checkLeaderNatValue, cardano-protocol
    // TPraos/BlockHeader.hs:400 at a8202cd7f3), where prefix minus binds looser than `*`, so the
    // product is floored first and negated second. Negating σ first floors a positive product
    // instead and lands one unit in the last place lower whenever σ·c is not a multiple of
    // 10^-34, which refuses leader values the ledger accepts (defect C15).
    FixedPoint c = lnOneMinusF(f);
    FixedPoint x =
        FixedPoint.ofRational(sigma.numerator(), sigma.denominator()).multiply(c).negate();
    FixedPoint recipQ = FixedPoint.ofRational(certNatMax, certNatMax.subtract(leaderValue));
    return NonIntegral.taylorExpCmp(TAYLOR_BOUND, recipQ, x) == NonIntegral.CompareResult.BELOW;
  }

  /**
   * #156 Gate 2 (lode/plan/leadership-enforcement-flip.md) diagnostic: the leader probability
   * {@code p = 1 − (1 − f)^σ} for relative stake {@code σ} under active-slot coefficient {@code f},
   * <b>materialised</b> in the same 34-digit {@link FixedPoint} substrate {@link #isLeader} uses —
   * never a lossy {@code double}. {@link #isLeader} itself never needs this number: it compares the
   * un-materialised {@code e^x} against {@code recipQ} via the early-exiting {@link
   * NonIntegral#taylorExpCmp}. This exists solely so a monitor-mode would-be-reject log can show a
   * human the actual threshold a leader value missed (and by how much), without attaching a
   * debugger. Mirrors {@link #isLeader}'s exact shortcut precedence — {@code f ≥ 1} checked
   * <b>before</b> {@code σ ≤ 0} (at {@code f = 1} the ledger's check succeeds for every leader
   * value whatever the stake, the corner {@link #isLeader}'s own javadoc calls out) — so the two
   * never disagree at either boundary.
   */
  public static FixedPoint leaderProbability(Ratio sigma, Ratio f) {
    if (f.compareTo(Ratio.ONE) >= 0) {
      return FixedPoint.ONE; // the check always succeeds at f = 1, whatever σ
    }
    if (sigma.compareTo(Ratio.ZERO) <= 0) {
      return FixedPoint.ZERO;
    }
    FixedPoint lnOneMinusF = lnOneMinusF(f);
    FixedPoint sigmaFp = FixedPoint.ofRational(sigma.numerator(), sigma.denominator());
    FixedPoint oneMinusFPowSigma = NonIntegral.exp(sigmaFp.multiply(lnOneMinusF));
    return FixedPoint.ONE.subtract(oneMinusFPowSigma);
  }
}
