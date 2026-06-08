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

import java.math.BigInteger;

/**
 * A faithful port of cardano-ledger's {@code Cardano.Ledger.NonIntegral} over {@link FixedPoint}
 * (Digits34): natural log via a continued fraction ({@link #ln}) and the early-exiting Taylor
 * comparison of {@code e^x} against a threshold ({@link #taylorExpCmp}). The Praos VRF leader check
 * is decided entirely in this substrate, so it must match the reference's algorithm and rounding
 * exactly (review M-5). Recursion in the Haskell source is rendered as bounded loops here.
 */
public final class NonIntegral {

  private NonIntegral() {}

  /** {@code eps = 1 / 10^24} — the continued-fraction / Taylor convergence threshold. */
  private static final FixedPoint EPS = FixedPoint.ofRational(BigInteger.ONE, BigInteger.TEN.pow(24));

  /** {@code exp1 = exp' 1} — Euler's number in the FixedPoint substrate (computed once). */
  private static final FixedPoint EXP1 = exp(FixedPoint.ONE);

  /** The three-way outcome of {@link #taylorExpCmp}. */
  public enum CompareResult {
    BELOW,
    ABOVE,
    MAX_REACHED
  }

  /**
   * Natural logarithm (cardano-ledger {@code ln'}): split off the integer part {@code n} with
   * {@code e^n <= x < e^(n+1)}, then add the continued-fraction approximation of {@code ln(1 + x')}
   * for {@code x' = x/e^n - 1 ∈ [0, e-1)}. Domain {@code x > 0}.
   */
  public static FixedPoint ln(FixedPoint x) {
    if (x.signum() <= 0) {
      throw new ArithmeticException("ln domain error: " + x.raw());
    }
    BigInteger n = findE(EXP1, x);
    FixedPoint xPrime = x.divide(EXP1.ipow(n.longValueExact())).subtract(FixedPoint.ONE);
    return FixedPoint.ofInteger(n).add(lncf(1000, xPrime));
  }

  /** Exponential (cardano-ledger {@code exp'}): {@code (e^(x/⌈x⌉))^⌈x⌉}, the inner part by Taylor. */
  public static FixedPoint exp(FixedPoint x) {
    if (x.signum() < 0) {
      return FixedPoint.ONE.divide(exp(x.negate()));
    }
    BigInteger n = x.ceilingToInteger(); // scaleExp: ceiling x
    FixedPoint scaled = n.signum() == 0 ? x : x.divide(FixedPoint.ofInteger(n)); // x / ⌈x⌉
    FixedPoint taylor = taylorExp(scaled);
    return taylor.ipow(n.longValueExact());
  }

  /** {@code taylorExp 1000 1 x 1 1 1}: the e^x Taylor series for {@code x} small (scaled into [0,1]). */
  private static FixedPoint taylorExp(FixedPoint x) {
    FixedPoint lastX = FixedPoint.ONE;
    FixedPoint acc = FixedPoint.ONE;
    FixedPoint divisor = FixedPoint.ONE;
    for (int n = 1; n < 1000; n++) {
      FixedPoint nextX = lastX.multiply(x).divide(divisor);
      if (nextX.abs().compareTo(EPS) < 0) {
        return acc;
      }
      acc = acc.add(nextX);
      lastX = nextX;
      divisor = divisor.add(FixedPoint.ONE);
    }
    return acc;
  }

  /**
   * Compare a threshold {@code cmp} against {@code e^x}, accumulating the Taylor series and exiting
   * as soon as the error bound {@code |term * boundX|} separates {@code cmp} from the running sum
   * (cardano-ledger {@code taylorExpCmp}).
   */
  public static CompareResult taylorExpCmp(FixedPoint boundX, FixedPoint cmp, FixedPoint x) {
    FixedPoint err = x;
    FixedPoint acc = FixedPoint.ONE;
    FixedPoint divisor = FixedPoint.ONE;
    for (int n = 0; n < 1000; n++) {
      FixedPoint divisorNext = divisor.add(FixedPoint.ONE);
      FixedPoint nextX = err;
      FixedPoint errNext = err.multiply(x).divide(divisorNext);
      FixedPoint accNext = acc.add(nextX);
      FixedPoint errorTerm = errNext.multiply(boundX).abs();
      if (cmp.compareTo(accNext.add(errorTerm)) >= 0) {
        return CompareResult.ABOVE;
      }
      if (cmp.compareTo(accNext.subtract(errorTerm)) < 0) {
        return CompareResult.BELOW;
      }
      err = errNext;
      acc = accNext;
      divisor = divisorNext;
    }
    return CompareResult.MAX_REACHED;
  }

  /** {@code lncf}: continued fraction for {@code ln(1 + x)}, {@code x ∈ [0, ∞)}. */
  private static FixedPoint lncf(int maxN, FixedPoint x) {
    if (x.signum() < 0) {
      throw new ArithmeticException("lncf domain error: " + x.raw());
    }
    // Recurrence A_n = b_n*A_{n-1} + a_n*A_{n-2}, B_n = b_n*B_{n-1} + a_n*B_{n-2}; start at
    // A_{-1}=1,B_{-1}=0, A_0=0,B_0=1. a_0=x, a_{2k-1}=a_{2k}=k^2·x; b_n=n+1.
    FixedPoint aNm2 = FixedPoint.ONE;
    FixedPoint bNm2 = FixedPoint.ZERO;
    FixedPoint aNm1 = FixedPoint.ZERO;
    FixedPoint bNm1 = FixedPoint.ONE;
    FixedPoint lastVal = null;
    FixedPoint xn = x;
    for (int n = 0; ; n++) {
      FixedPoint an = aAt(n, x);
      FixedPoint bn = FixedPoint.ofInteger(n + 1L);
      FixedPoint aN = bn.multiply(aNm1).add(an.multiply(aNm2));
      FixedPoint bN = bn.multiply(bNm1).add(an.multiply(bNm2));
      xn = aN.divide(bN);
      if (n == maxN) {
        return xn;
      }
      if (lastVal != null && xn.subtract(lastVal).abs().compareTo(EPS) < 0) {
        return xn;
      }
      lastVal = xn;
      aNm2 = aNm1;
      bNm2 = bNm1;
      aNm1 = aN;
      bNm1 = bN;
    }
  }

  /** The {@code a_n} sequence for {@link #lncf}: {@code a_0 = x}; {@code a_{2k-1}=a_{2k}=k^2·x}. */
  private static FixedPoint aAt(int i, FixedPoint x) {
    if (i == 0) {
      return x;
    }
    long k = (i + 1L) / 2L;
    return x.multiply(FixedPoint.ofInteger(k * k));
  }

  /** {@code findE e x}: the integer {@code n} with {@code e^n <= x < e^(n+1)}. */
  private static BigInteger findE(FixedPoint e, FixedPoint x) {
    BigInteger[] bounds = bound(e, x, FixedPoint.ONE.divide(e), e, BigInteger.valueOf(-1), BigInteger.ONE);
    return contract(e, x, bounds[0], bounds[1]);
  }

  /** Double the bounds until {@code factor^l <= x <= factor^u}. */
  private static BigInteger[] bound(
      FixedPoint factor, FixedPoint x, FixedPoint low, FixedPoint high, BigInteger l, BigInteger u) {
    while (!(low.compareTo(x) <= 0 && x.compareTo(high) <= 0)) {
      low = low.multiply(low);
      high = high.multiply(high);
      l = l.shiftLeft(1);
      u = u.shiftLeft(1);
    }
    return new BigInteger[] {l, u};
  }

  /** Bisect to the smallest integer power with {@code factor^n <= x < factor^(n+1)}. */
  private static BigInteger contract(FixedPoint factor, FixedPoint x, BigInteger l, BigInteger u) {
    while (!l.add(BigInteger.ONE).equals(u)) {
      BigInteger mid = l.add(u.subtract(l).shiftRight(1));
      if (x.compareTo(factor.ipow(mid.longValueExact())) < 0) {
        u = mid;
      } else {
        l = mid;
      }
    }
    return l;
  }
}
