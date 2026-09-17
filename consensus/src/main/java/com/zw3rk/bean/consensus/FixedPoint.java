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

import java.math.BigInteger;

/**
 * A faithful port of cardano-ledger's {@code FixedPoint = Digits34} ({@code Data.Fixed.Fixed E34}):
 * a fixed-point number with a resolution of {@code 10^34}, represented as an integer {@code m}
 * standing for the value {@code m / 10^34}. The leader-election threshold math ({@link
 * NonIntegral#ln}, {@link NonIntegral#taylorExpCmp}) must use <em>exactly</em> this substrate —
 * same scale, same rounding — so our VRF leader check agrees with the ledger bit-for-bit even in
 * the razor-thin boundary band (review M-5).
 *
 * <p>Crucially, {@code Data.Fixed} rounds <em>toward negative infinity</em> (Haskell {@code div})
 * for multiplication, division and {@code fromRational}, and these operate on signed values here
 * (the log of {@code 1 − f} is negative), so {@link #floorDiv} is used throughout — never {@link
 * BigInteger#divide}, which truncates toward zero.
 */
public record FixedPoint(BigInteger raw) {

  /** The resolution {@code 10^34}: the integer {@code raw} represents {@code raw / SCALE}. */
  public static final BigInteger SCALE = BigInteger.TEN.pow(34);

  public static final FixedPoint ZERO = new FixedPoint(BigInteger.ZERO);
  public static final FixedPoint ONE = ofInteger(1);

  /** {@code fromInteger i = MkFixed (i * 10^34)}. */
  public static FixedPoint ofInteger(long i) {
    return new FixedPoint(BigInteger.valueOf(i).multiply(SCALE));
  }

  public static FixedPoint ofInteger(BigInteger i) {
    return new FixedPoint(i.multiply(SCALE));
  }

  /** {@code fromRational (num/den) = MkFixed (floor (num * 10^34 / den))}. */
  public static FixedPoint ofRational(BigInteger num, BigInteger den) {
    return new FixedPoint(floorDiv(num.multiply(SCALE), den));
  }

  public FixedPoint add(FixedPoint o) {
    return new FixedPoint(raw.add(o.raw));
  }

  public FixedPoint subtract(FixedPoint o) {
    return new FixedPoint(raw.subtract(o.raw));
  }

  /** {@code (MkFixed a) * (MkFixed b) = MkFixed (div (a*b) 10^34)} — floored. */
  public FixedPoint multiply(FixedPoint o) {
    return new FixedPoint(floorDiv(raw.multiply(o.raw), SCALE));
  }

  /** {@code (MkFixed a) / (MkFixed b) = MkFixed (div (a*10^34) b)} — floored. */
  public FixedPoint divide(FixedPoint o) {
    return new FixedPoint(floorDiv(raw.multiply(SCALE), o.raw));
  }

  public FixedPoint negate() {
    return new FixedPoint(raw.negate());
  }

  public FixedPoint abs() {
    return new FixedPoint(raw.abs());
  }

  public int compareTo(FixedPoint o) {
    return raw.compareTo(o.raw);
  }

  public int signum() {
    return raw.signum();
  }

  /** {@code floor :: Fixed -> Integer} (toward negative infinity). */
  public BigInteger floorToInteger() {
    return floorDiv(raw, SCALE);
  }

  /** {@code ceiling :: Fixed -> Integer} ({@code -(floor (-x))}). */
  public BigInteger ceilingToInteger() {
    return floorDiv(raw.negate(), SCALE).negate();
  }

  /**
   * Integer power by squaring (cardano-ledger {@code ipow} / {@code ipow'}); negative {@code n} is
   * a reciprocal.
   */
  public FixedPoint ipow(long n) {
    if (n < 0) {
      if (n == Long.MIN_VALUE) {
        throw new IllegalArgumentException("exponent cannot be Long.MIN_VALUE");
      }
      return ONE.divide(ipowNonNeg(-n));
    }
    return ipowNonNeg(n);
  }

  private FixedPoint ipowNonNeg(long n) {
    if (n == 0) {
      return ONE;
    }
    if ((n & 1L) == 0L) {
      FixedPoint y = ipowNonNeg(n / 2);
      return y.multiply(y);
    }
    return multiply(ipowNonNeg(n - 1));
  }

  /** Floor division (toward negative infinity), matching Haskell {@code div}. */
  static BigInteger floorDiv(BigInteger a, BigInteger b) {
    BigInteger[] qr = a.divideAndRemainder(b);
    BigInteger q = qr[0];
    // divideAndRemainder truncates toward zero; correct down when the remainder sign disagrees with
    // b.
    if (qr[1].signum() != 0 && qr[1].signum() != b.signum()) {
      q = q.subtract(BigInteger.ONE);
    }
    return q;
  }
}
