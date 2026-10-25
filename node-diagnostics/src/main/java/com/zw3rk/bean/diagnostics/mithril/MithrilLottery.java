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
package com.zw3rk.bean.diagnostics.mithril;

import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigInteger;

/**
 * The Mithril STM lottery eligibility check (mithril-stm {@code
 * proof_system/concatenation/eligibility.rs}): a single signature wins the lottery for an index iff
 * its 512-bit eval {@code ev} satisfies {@code p < 1 − (1 − phi_f)^w}, where {@code p = ev / 2^512}
 * and {@code w = stake / total_stake}.
 *
 * <p>This is <b>precision-critical</b>: a naive {@code double} computation diverges from the
 * aggregator near the threshold, accepting/rejecting different tickets and so mis-verifying the
 * aggregate signature. We port upstream's exact {@code num-integer} backend — the comparison is
 * rearranged to {@code q < exp(x)} with {@code q = 1/(1−p) = ev_max/(ev_max−ev)} and {@code x =
 * −w·c}, {@code c = ln(1−phi_f)}, evaluated by a Taylor series over exact {@link Ratio}
 * (BigInteger) arithmetic with a bounded error term for an early, exact decision. (Upstream's
 * alternative {@code rug} 117-bit-float backend yields the same result — asserted by its own
 * proptest, which we also port in {@code LotteryTest}.)
 */
public final class MithrilLottery {

  private MithrilLottery() {}

  /** {@code f64::EPSILON} — the phi_f == 1 short-circuit threshold upstream uses. */
  private static final double EPSILON = Math.ulp(1.0);

  /** {@code 2^512} — the max eval value (ev is a 64-byte little-endian natural). */
  private static final BigInteger EV_MAX = BigInteger.TWO.pow(512);

  /** The error-term multiplier {@code M = 3} (upstream's conservative bound for |x| in range). */
  private static final Ratio THREE = Ratio.ofLong(3);

  /** Whether a single signature with eval {@code ev} (64 bytes, little-endian) won the lottery. */
  public static boolean isWon(double phiF, byte[] ev, long stake, long totalStake) {
    if (Math.abs(phiF - 1.0) < EPSILON) {
      return true; // phi_f == 1 ⇒ every ticket wins
    }
    return isWonWithExponent(signerExponent(lnOneMinusPhiF(phiF), stake, totalStake), ev);
  }

  /**
   * R5-S3-13: {@code c = ln(1 − phi_f)} (< 0), hoistable per certificate since it depends only on
   * phi_f.
   */
  static Ratio lnOneMinusPhiF(double phiF) {
    return Ratio.fromDouble(Math.log(1.0 - phiF));
  }

  /**
   * R5-S3-13: {@code x = −w·c} (> 0) with {@code w = stake / totalStake}, hoistable per signer
   * since it is constant across that signer's lottery indices.
   */
  static Ratio signerExponent(Ratio c, long stake, long totalStake) {
    return new Ratio(BigInteger.valueOf(stake), BigInteger.valueOf(totalStake))
        .multiply(c)
        .negate();
  }

  /**
   * R5-S3-13: whether the eval {@code ev} (64 bytes, little-endian) wins under exponent {@code x}.
   */
  static boolean isWonWithExponent(Ratio x, byte[] ev) {
    BigInteger evValue = evToBigInteger(ev);
    Ratio q = new Ratio(EV_MAX, EV_MAX.subtract(evValue)); // ev_max / (ev_max − ev) = 1/(1−p)
    return taylorComparison(1000, q, x);
  }

  static boolean isWonWithExponentOwned(Ratio x, byte[] ownedEv) {
    BigInteger evValue = evToBigIntegerInPlace(ownedEv);
    Ratio q = new Ratio(EV_MAX, EV_MAX.subtract(evValue));
    return taylorComparison(1000, q, x);
  }

  static BigInteger evToBigIntegerInPlace(byte[] ownedEv) {
    for (int i = 0, j = ownedEv.length - 1; i < j; i++, j--) {
      byte tmp = ownedEv[i];
      ownedEv[i] = ownedEv[j];
      ownedEv[j] = tmp;
    }
    return new BigInteger(1, ownedEv);
  }

  /**
   * Whether {@code cmp < exp(x)}, via the Taylor expansion of {@code exp} with an early exact stop:
   * once {@code cmp} is provably above ({@code phi + error}) or below ({@code phi − error}) the
   * running approximation, decide. {@code error = |next term| · 3}. Returns false if 1000 terms are
   * inconclusive. Faithful port of upstream {@code taylor_comparison}.
   */
  static boolean taylorComparison(int bound, Ratio cmp, Ratio x) {
    Ratio newX = x;
    Ratio phi = Ratio.ONE;
    long divisor = 1;
    for (int i = 0; i < bound; i++) {
      phi = phi.add(newX);
      divisor += 1;
      newX = newX.multiply(x).divide(Ratio.ofLong(divisor));
      Ratio errorTerm = newX.abs().multiply(THREE);
      if (cmp.compareTo(phi.add(errorTerm)) > 0) {
        return false;
      } else if (cmp.compareTo(phi.subtract(errorTerm)) < 0) {
        return true;
      }
    }
    return false;
  }

  /**
   * Interpret the 64-byte {@code ev} as a little-endian unsigned integer (Rust {@code
   * from_bytes_le}).
   */
  static BigInteger evToBigInteger(byte[] ev) {
    byte[] bigEndian = new byte[ev.length];
    for (int i = 0; i < ev.length; i++) {
      bigEndian[i] = ev[ev.length - 1 - i];
    }
    return new BigInteger(1, bigEndian);
  }
}
