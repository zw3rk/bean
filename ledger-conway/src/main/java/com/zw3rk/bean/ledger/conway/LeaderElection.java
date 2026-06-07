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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.crypto.Blake2b;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.nio.ByteBuffer;

/**
 * Praos slot-leadership: turn a slot's VRF output into a leader value and decide whether a pool
 * with relative stake {@code σ} leads, given the active-slot coefficient {@code f}. (Conway/Praos —
 * placed with the Praos {@link Nonce} logic; a consensus module is its eventual home.)
 *
 * <p>Per {@code ouroboros-consensus} {@code Praos/VRF.hs} and cardano-ledger {@code
 * checkLeaderNatValue}: the VRF input is {@code Blake2b256(word64BE(slot) ‖ epochNonce)}; the
 * leader value is {@code bytesToNatural(Blake2b256("L" ‖ vrfOutput))} over {@code certNatMax =
 * 2^256}; a pool leads iff {@code leaderValue / 2^256 < 1 − (1 − f)^σ}. That irrational threshold
 * is decided exactly as the ledger does — comparing {@code 1/(1−p) = certNatMax/(certNatMax −
 * leaderValue)} against {@code e^x} with {@code x = −σ·ln(1−f)} via a Taylor expansion with an
 * error-term early exit ({@code taylorExpCmp}). We mirror that algorithm at high precision;
 * byte-exact agreement with the ledger's fixed-point is part of the M3.5 devnet cross-check.
 */
public final class LeaderElection {

  private LeaderElection() {}

  /** {@code certNatMax = 2^256} — the leader value ranges over a Blake2b-256 hash. */
  public static final BigInteger CERT_NAT_MAX = BigInteger.TWO.pow(256);

  private static final MathContext MC = new MathContext(50);
  private static final BigDecimal EPSILON = BigDecimal.ONE.scaleByPowerOfTen(-48);
  private static final BigDecimal CERT_NAT_MAX_BD = new BigDecimal(CERT_NAT_MAX);
  private static final byte LEADER_TAG = (byte) 'L';

  /** The VRF input for {@code slot}: {@code Blake2b256(word64BE(slot) ‖ epochNonce)}. */
  public static byte[] vrfInput(long slot, byte[] epochNonce) {
    return Blake2b.hash256(
        ByteBuffer.allocate(Long.BYTES + epochNonce.length).putLong(slot).put(epochNonce).array());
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
   * active-slot coefficient {@code f}. Since the leader probability is {@code p = 1 − (1 − f)^σ}, a
   * zero-stake pool ({@code σ ≤ 0}) has {@code p = 0} and never leads — even at {@code f = 1};
   * conversely {@code f = 1} with positive stake always leads ({@code p = 1}). The {@code σ ≤ 0}
   * guard must therefore precede the {@code f = 1} shortcut.
   */
  public static boolean isLeader(BigInteger leaderValue, Ratio sigma, Ratio f) {
    if (sigma.compareTo(Ratio.ZERO) <= 0) {
      return false;
    }
    if (f.compareTo(Ratio.ONE) >= 0) {
      return true;
    }
    BigDecimal c = lnOneMinus(f); // ln(1 − f) < 0
    BigDecimal x = toBigDecimal(sigma).multiply(c.negate(), MC); // −σ·ln(1−f) > 0
    BigDecimal recipQ =
        CERT_NAT_MAX_BD.divide(new BigDecimal(CERT_NAT_MAX.subtract(leaderValue)), MC);
    // Leader iff recipQ < e^x (the BELOW case of the ledger's taylorExpCmp).
    return expCmpBelow(recipQ, x);
  }

  /** {@code ln(1 − f) = −Σ_{k≥1} f^k / k} (converges for {@code 0 ≤ f < 1}). */
  private static BigDecimal lnOneMinus(Ratio f) {
    BigDecimal fbd = toBigDecimal(f);
    BigDecimal sum = BigDecimal.ZERO;
    BigDecimal power = fbd; // f^k, starting k = 1
    for (int k = 1; k <= 100_000; k++) {
      BigDecimal term = power.divide(BigDecimal.valueOf(k), MC);
      sum = sum.add(term, MC);
      if (term.abs().compareTo(EPSILON) < 0) {
        break;
      }
      power = power.multiply(fbd, MC);
    }
    return sum.negate();
  }

  /**
   * True iff {@code cmp < e^x}, computing {@code e^x} term by term and exiting as soon as the
   * running sum's error bound separates it from {@code cmp} — the {@code BELOW} result of
   * cardano-ledger's {@code taylorExpCmp 3}.
   */
  private static boolean expCmpBelow(BigDecimal cmp, BigDecimal x) {
    BigDecimal boundX = BigDecimal.valueOf(3);
    BigDecimal err = x;
    BigDecimal acc = BigDecimal.ONE;
    BigDecimal divisor = BigDecimal.ONE;
    for (int n = 0; n < 1000; n++) {
      BigDecimal accNext = acc.add(err, MC); // err is the current Taylor term
      BigDecimal divisorNext = divisor.add(BigDecimal.ONE);
      BigDecimal errNext = err.multiply(x, MC).divide(divisorNext, MC);
      BigDecimal errorTerm = errNext.multiply(boundX, MC).abs();
      if (cmp.compareTo(accNext.add(errorTerm)) >= 0) {
        return false; // ABOVE: cmp ≥ e^x
      }
      if (cmp.compareTo(accNext.subtract(errorTerm)) < 0) {
        return true; // BELOW: cmp < e^x
      }
      err = errNext;
      acc = accNext;
      divisor = divisorNext;
    }
    return false; // undecided within the iteration bound — treat as not leading
  }

  private static BigDecimal toBigDecimal(Ratio r) {
    return new BigDecimal(r.numerator()).divide(new BigDecimal(r.denominator()), MC);
  }
}
