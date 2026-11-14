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
 * An exact rational over {@link BigInteger}, reduced and with a positive denominator. The reward
 * calculation must be bit-exact, so all intermediate arithmetic stays rational and is rounded
 * (floored) only at the points the ledger specifies — never via floating point. Mirrors Amaru's
 * {@code Ratio<BigUint>} usage; {@link #floor} is toward negative infinity for a negative ratio.
 */
public record Ratio(BigInteger numerator, BigInteger denominator) {

  public static final Ratio ZERO = of(0, 1);
  public static final Ratio ONE = of(1, 1);

  public Ratio {
    if (denominator.signum() == 0) {
      throw new ArithmeticException("rational with zero denominator");
    }
    if (denominator.signum() < 0) {
      numerator = numerator.negate();
      denominator = denominator.negate();
    }
    BigInteger gcd = numerator.gcd(denominator);
    if (gcd.signum() != 0 && !gcd.equals(BigInteger.ONE)) {
      numerator = numerator.divide(gcd);
      denominator = denominator.divide(gcd);
    }
  }

  public static Ratio of(long numerator, long denominator) {
    return new Ratio(BigInteger.valueOf(numerator), BigInteger.valueOf(denominator));
  }

  public static Ratio ofLong(long whole) {
    return new Ratio(BigInteger.valueOf(whole), BigInteger.ONE);
  }

  /**
   * The EXACT rational value of an IEEE-754 {@code double} — {@code sign · mantissa · 2^exponent}
   * via the standard integer decomposition (matching Rust {@code num-rational}'s {@code
   * Ratio::from_f64}, used by the Mithril lottery). {@code d} must be finite.
   */
  public static Ratio fromDouble(double d) {
    if (d == 0.0) {
      return ZERO;
    }
    if (Double.isNaN(d) || Double.isInfinite(d)) {
      throw new IllegalArgumentException("cannot represent " + d + " as an exact rational");
    }
    long bits = Double.doubleToLongBits(d);
    int sign = (bits >> 63) == 0 ? 1 : -1;
    int exponent = (int) ((bits >> 52) & 0x7ffL);
    long mantissa =
        exponent == 0
            ? (bits & 0xfffffffffffffL) << 1
            : (bits & 0xfffffffffffffL) | 0x10000000000000L;
    exponent -= 1075; // bias (1023) + mantissa width (52)
    BigInteger numer = BigInteger.valueOf(sign).multiply(BigInteger.valueOf(mantissa));
    return exponent < 0
        ? new Ratio(numer, BigInteger.ONE.shiftLeft(-exponent))
        : new Ratio(numer.shiftLeft(exponent), BigInteger.ONE);
  }

  /** {@code -this}. */
  public Ratio negate() {
    return new Ratio(numerator.negate(), denominator);
  }

  /** {@code |this|}. */
  public Ratio abs() {
    return numerator.signum() < 0 ? negate() : this;
  }

  public Ratio add(Ratio o) {
    return new Ratio(
        numerator.multiply(o.denominator).add(o.numerator.multiply(denominator)),
        denominator.multiply(o.denominator));
  }

  public Ratio subtract(Ratio o) {
    return new Ratio(
        numerator.multiply(o.denominator).subtract(o.numerator.multiply(denominator)),
        denominator.multiply(o.denominator));
  }

  public Ratio multiply(Ratio o) {
    return new Ratio(numerator.multiply(o.numerator), denominator.multiply(o.denominator));
  }

  public Ratio divide(Ratio o) {
    return new Ratio(numerator.multiply(o.denominator), denominator.multiply(o.numerator));
  }

  public int compareTo(Ratio o) {
    // denominators are positive, so cross-multiplication preserves the ordering.
    return numerator.multiply(o.denominator).compareTo(o.numerator.multiply(denominator));
  }

  public Ratio min(Ratio o) {
    return compareTo(o) <= 0 ? this : o;
  }

  /**
   * Floor to a {@link BigInteger} lovelace — the wide floor that never overflows. Toward negative
   * infinity, as Haskell's {@code floor} in upstream's {@code rationalToCoinViaFloor}
   * (cardano-ledger {@code a8202cd7f3}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:141-142}): BigInteger division truncates
   * toward zero, so a negative ratio with a remainder steps down one (HC44 — {@code
   * Rewards.incentives} over negative reserves).
   *
   * <p>Reward-calc intermediates (e.g. {@code maxPool}) are kept in this wide form so a large
   * intermediate product cannot overflow a {@code long} before it is combined and floored down to
   * the final in-range lovelace amount (task&nbsp;#54). Only the <em>final</em> per-credential
   * reward / pot delta is narrowed via {@link #floorToLong}.
   */
  public BigInteger floor() {
    BigInteger[] quotientAndRemainder = numerator.divideAndRemainder(denominator);
    // The denominator is positive, so a negative remainder means a negative non-integral ratio.
    return quotientAndRemainder[1].signum() < 0
        ? quotientAndRemainder[0].subtract(BigInteger.ONE)
        : quotientAndRemainder[0];
  }

  /**
   * {@link #floor()} narrowed to a {@code long} lovelace.
   *
   * <p>Throws {@link ArithmeticException} if the floored value exceeds {@code long} range — the
   * final in-range narrowing point; genuine lovelace amounts fit (max supply {@code 45e15 < 2^63}).
   */
  public long floorToLong() {
    return floor().longValueExact();
  }

  /**
   * Round up to the next integer — the rounding {@code txscriptfee} uses (cardano-ledger {@code
   * txscriptfee prices exunits = Coin $ ceiling $ …}). Exact: the quotient is bumped only when the
   * division leaves a positive remainder, so an integral ratio is returned unchanged.
   *
   * <p>Defined for non-negative ratios, which is what the fee terms are. {@code BigInteger}
   * division truncates toward zero, so for a negative ratio this would return the truncation
   * rather than the true ceiling; no fee path produces one.
   */
  public BigInteger ceiling() {
    BigInteger[] quotientAndRemainder = numerator.divideAndRemainder(denominator);
    return quotientAndRemainder[1].signum() > 0
        ? quotientAndRemainder[0].add(BigInteger.ONE)
        : quotientAndRemainder[0];
  }

  /**
   * {@link #ceiling()} narrowed to a {@code long} lovelace. Throws {@link ArithmeticException} if
   * the value exceeds {@code long} range — genuine fees fit (max supply {@code 45e15 < 2^63}).
   */
  public long ceilingToLong() {
    return ceiling().longValueExact();
  }
}
