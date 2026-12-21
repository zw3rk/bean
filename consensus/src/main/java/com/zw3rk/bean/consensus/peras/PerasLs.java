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
package com.zw3rk.bean.consensus.peras;

import com.zw3rk.bean.consensus.FixedPoint;
import com.zw3rk.bean.consensus.NonIntegral;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * Local sortition (LS) for non-persistent Peras committee members: the {@code LS} component of
 * the weighted Fait-Accompli scheme, verified against upstream {@code Committee/LS.hs} (FAIT
 * ACCOMPLI, CCS '23 §2.3).
 *
 * <p>Arithmetic is Cardano's {@code FixedPoint = Fixed E34} substrate ({@link FixedPoint} /
 * {@link NonIntegral}, the same types the leader-election threshold math uses): a fixed-point
 * number at resolution {@code 10^-34} with floored {@code *}/{@code /} toward {@code -∞},
 * matching upstream {@code Data.Fixed}. {@code normalizedVrf} and {@code lambda} are built with
 * {@link FixedPoint#ofRational}, so dust with {@code 0 < lambda < 10^-34} underflows cleanly to
 * {@code 0} exactly as upstream's {@code fromRational} does, and the unbounded {@code BigInteger}
 * integer part makes the alternating Taylor sum for {@code e^-lambda} immune to the catastrophic
 * cancellation a 34-significant-digit floating-point {@code BigDecimal} suffers at large
 * {@code lambda} (intermediate terms peak far above the final sum). A voter's expected seat
 * count is the Poisson mean {@code lambda = nonPersistentCommitteeSize * voterStake /
 * totalNonPersistentStake}; the normalized VRF output is compared against the Poisson orders
 * {@code n*k!/lambda^k} and the seat count is the index of the first order that is not certainly
 * below {@code e^-lambda} (upstream {@code taylorExpCmpFirstNonLower} over the shared Taylor
 * state for {@code e^-lambda}).
 *
 * <p><b>tweag#234 fix.</b> Upstream passes the constant {@code boundX = 3} as the Taylor error
 * bound, which is only sound for {@code lambda <= ln(3) ≈ 1.0986}: the error term {@code |term *
 * boundX|} then understates the true remainder, so a comparison can be decided BELOW too early
 * for large {@code lambda}. This implementation uses {@code boundX = 3} only for {@code lambda
 * <= 1} (where {@code e^lambda <= e < 3}, so 3 safely overestimates the bound — and every {@code
 * PerasWfa.split} output satisfies {@code lambda <= 1} anyway), and {@code boundX = 2 *
 * exp(lambda)} via {@link NonIntegral#exp} (scaling-and-squaring, never under-converged, no
 * unscaled Taylor loop) for {@code lambda > 1}, so {@code lambda > ln(3)} is handled soundly, still
 * capped at upstream's 1000 shared iterations, after which the current order is treated as
 * not-below, exactly as upstream's {@code maxN} stop does.
 */
public final class PerasLs {

  /**
   * Legacy 34-significant-digit context, retained for API compatibility only. The sortition math
   * no longer computes in floating point: it runs entirely in the {@link FixedPoint} substrate.
   *
   * @deprecated sortition arithmetic is {@code FixedPoint} ({@code Fixed E34}) since H-1.
   */
  @Deprecated
  public static final MathContext MC_34 = new MathContext(34, RoundingMode.HALF_EVEN);

  /** Upstream's shared Taylor iteration cap. */
  static final int MAX_TAYLOR_ITERATIONS = 1000;

  private PerasLs() {}

  /**
   * The number of non-persistent seats a 48-byte BLS VRF output grants its holder.
   *
   * @param nonPersistentCommitteeSize expected non-persistent committee size ({@code nNP})
   * @param totalNonPersistentStake total stake of all non-persistent candidates
   * @param voterStake the voter's absolute stake
   * @param vrfSignature the 48-byte BLS VRF output
   * @return the seat count; {@code 0} when the voter wins no seat (or has no stake)
   */
  public static long localSortitionNumSeats(
      long nonPersistentCommitteeSize,
      BigInteger totalNonPersistentStake,
      BigInteger voterStake,
      byte[] vrfSignature) {
    Objects.requireNonNull(vrfSignature, "vrfSignature");
    BigInteger natural = PerasBls.signatureNatural(vrfSignature);
    FixedPoint normalized =
        FixedPoint.ofRational(natural, PerasBls.SIGNATURE_NATURAL_MAX);
    return localSortitionNumSeats(
        nonPersistentCommitteeSize, totalNonPersistentStake, voterStake, normalized);
  }

  /**
   * The number of non-persistent seats for an already-normalized VRF output in {@code [0, 1]},
   * in the {@link FixedPoint} substrate.
   */
  public static long localSortitionNumSeats(
      long nonPersistentCommitteeSize,
      BigInteger totalNonPersistentStake,
      BigInteger voterStake,
      FixedPoint normalizedVrfOutput) {
    Objects.requireNonNull(totalNonPersistentStake, "totalNonPersistentStake");
    Objects.requireNonNull(voterStake, "voterStake");
    Objects.requireNonNull(normalizedVrfOutput, "normalizedVrfOutput");
    if (nonPersistentCommitteeSize < 0
        || totalNonPersistentStake.signum() < 0
        || voterStake.signum() < 0) {
      throw new IllegalArgumentException("local sortition sizes and stakes must be non-negative");
    }
    if (normalizedVrfOutput.signum() < 0
        || normalizedVrfOutput.compareTo(FixedPoint.ONE) > 0) {
      throw new IllegalArgumentException(
          "normalized VRF output must lie in [0, 1]: " + normalizedVrfOutput.raw());
    }
    // No stake, no seats (upstream's first guard; also avoids a zero denominator).
    if (voterStake.signum() == 0 || totalNonPersistentStake.signum() == 0) {
      return 0;
    }
    FixedPoint lambda =
        FixedPoint.ofRational(
            BigInteger.valueOf(nonPersistentCommitteeSize).multiply(voterStake),
            totalNonPersistentStake);
    if (lambda.signum() <= 0) {
      return 0;
    }
    return expectedSeats(lambda, normalizedVrfOutput);
  }

  /**
   * The number of non-persistent seats for an already-normalized VRF output in {@code [0, 1]}.
   * The decimal is converted exactly to the {@link FixedPoint} substrate and the computation runs
   * there (H-1); retained for callers holding a {@link BigDecimal}.
   */
  public static long localSortitionNumSeats(
      long nonPersistentCommitteeSize,
      BigInteger totalNonPersistentStake,
      BigInteger voterStake,
      BigDecimal normalizedVrfOutput) {
    Objects.requireNonNull(normalizedVrfOutput, "normalizedVrfOutput");
    // Validate before conversion: fromBigDecimal floors, so 1 + 10^-35 would silently become 1.
    if (normalizedVrfOutput.compareTo(BigDecimal.ZERO) < 0
        || normalizedVrfOutput.compareTo(BigDecimal.ONE) > 0) {
      throw new IllegalArgumentException(
          "normalized VRF output must lie in [0, 1]: " + normalizedVrfOutput);
    }
    return localSortitionNumSeats(
        nonPersistentCommitteeSize,
        totalNonPersistentStake,
        voterStake,
        fromBigDecimal(normalizedVrfOutput));
  }

  /** Exact {@link BigDecimal} to {@link FixedPoint} conversion (floored, as {@code fromRational}). */
  static FixedPoint fromBigDecimal(BigDecimal value) {
    int scale = value.scale();
    if (scale >= 0) {
      return FixedPoint.ofRational(value.unscaledValue(), BigInteger.TEN.pow(scale));
    }
    return FixedPoint.ofInteger(value.unscaledValue().multiply(BigInteger.TEN.pow(-scale)));
  }

  /**
   * The Poisson expected-seat count (upstream {@code expectedSeats}): walk the orders
   * {@code o_1 = n/lambda}, {@code o_k = k * o_{k-1} / lambda} against {@code e^-lambda} and
   * return the 0-based index of the first order not certainly below it. Upstream's order list
   * is infinite, so its {@code fromMaybe 0} never triggers: when the shared Taylor budget is
   * exhausted at {@code maxN}, {@code decideOne} stops and the current index is returned. Hence
   * {@code normalizedVrf = 0} (every order {@code 0}, all below {@code e^-lambda}) yields the
   * cap-determined count (998 at {@code lambda = 1}, 802 at {@code lambda = 50}), exactly as
   * upstream {@code LS.hs} — not 0.
   */
  static long expectedSeats(FixedPoint lambda, FixedPoint normalizedVrf) {
    FixedPoint boundX = boundXFor(lambda); // >= e^{|x|} for x = -lambda; the tweag#234-safe bound
    TaylorState state =
        new TaylorState(0, lambda.negate(), lambda.negate(), FixedPoint.ONE, FixedPoint.ONE);
    FixedPoint order = normalizedVrf.divide(lambda);
    long index = 0;
    while (true) {
      TaylorStep step = decideOne(state, order, boundX);
      if (step instanceof TaylorStep.Stop) {
        return index;
      }
      state = ((TaylorStep.Below) step).state();
      index++;
      // o_{k+1} = (k+1) * o_k / lambda, with k = index (1-based count so far) + 1.
      FixedPoint kPlusOne = FixedPoint.ofInteger(index + 1);
      order = kPlusOne.multiply(order).divide(lambda);
    }
  }

  /** {@link BigDecimal} façade over {@link #expectedSeats(FixedPoint, FixedPoint)} (H-1 substrate). */
  static long expectedSeats(BigDecimal lambda, BigDecimal normalizedVrf) {
    return expectedSeats(fromBigDecimal(lambda), fromBigDecimal(normalizedVrf));
  }

  /**
   * The Taylor error bound: {@code 3} for {@code lambda <= 1} (safely {@code >= e^lambda} since
   * {@code e < 3}), else {@code 2 * exp(lambda)} from {@link NonIntegral#exp}'s
   * scaling-and-squaring. The factor {@code 2} (not {@code + 1}) keeps the bound strictly
   * {@code > e^lambda} for every {@code lambda > 1}: {@code exp}'s truncation error, magnified
   * by {@code ipow}, exceeds {@code 1} already at {@code lambda >= 55}.
   */
  static FixedPoint boundXFor(FixedPoint lambda) {
    return lambda.compareTo(FixedPoint.ONE) <= 0
        ? FixedPoint.ofInteger(3)
        : NonIntegral.exp(lambda).multiply(FixedPoint.ofInteger(2));
  }

  /**
   * The shared Taylor state for {@code e^x} (upstream {@code goList}/{@code decideOne}):
   * iteration {@code n}, the fixed {@code x}, the current term {@code err}, the partial sum
   * {@code acc} and the {@code divisor} of the next term.
   */
  record TaylorState(int n, FixedPoint x, FixedPoint err, FixedPoint acc, FixedPoint divisor) {}

  sealed interface TaylorStep permits TaylorStep.Stop, TaylorStep.Below {

    record Stop() implements TaylorStep {}

    record Below(TaylorState state) implements TaylorStep {}
  }

  /**
   * Decide one comparison {@code cmp} against {@code e^x}, advancing the shared Taylor state
   * term by term (upstream {@code decideOne}). Returns {@code Stop} when {@code cmp} is above
   * the expansion (or the iteration cap is reached), else {@code Below} with the advanced state.
   * All arithmetic is floored {@link FixedPoint} arithmetic.
   */
  static TaylorStep decideOne(TaylorState state, FixedPoint cmp, FixedPoint boundX) {
    TaylorState current = state;
    while (true) {
      if (current.n() >= MAX_TAYLOR_ITERATIONS) {
        return new TaylorStep.Stop();
      }
      FixedPoint divisorNext = current.divisor().add(FixedPoint.ONE);
      FixedPoint accNext = current.acc().add(current.err());
      FixedPoint errNext = current.err().multiply(current.x()).divide(divisorNext);
      FixedPoint errorTerm = errNext.multiply(boundX).abs();
      if (cmp.compareTo(accNext.add(errorTerm)) >= 0) {
        return new TaylorStep.Stop();
      }
      if (cmp.compareTo(accNext.subtract(errorTerm)) < 0) {
        return new TaylorStep.Below(
            new TaylorState(current.n() + 1, current.x(), errNext, accNext, divisorNext));
      }
      current = new TaylorState(current.n() + 1, current.x(), errNext, accNext, divisorNext);
    }
  }
}
