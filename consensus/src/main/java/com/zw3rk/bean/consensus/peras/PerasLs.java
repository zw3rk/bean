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
 * <p>Arithmetic is 34-digit fixed point, Cardano's {@code FixedPoint = Digits34}: {@link
 * MathContext} {@code (34, HALF_EVEN)} applied to every operation, mirroring upstream's
 * per-operation {@code Digits34} rounding. A voter's expected seat count is the Poisson mean
 * {@code lambda = nonPersistentCommitteeSize * voterStake / totalNonPersistentStake}; the
 * normalized VRF output is compared against the Poisson orders {@code n*k!/lambda^k} and the
 * seat count is the index of the first order that is not certainly below {@code e^-lambda}
 * (upstream {@code taylorExpCmpFirstNonLower} over the shared Taylor state for {@code e^-lambda}).
 *
 * <p><b>tweag#234 fix.</b> Upstream passes the constant {@code boundX = 3} as the Taylor error
 * bound, which is only sound for {@code lambda <= ln(3) ≈ 1.0986}: the error term {@code |term *
 * boundX|} then understates the true remainder, so a comparison can be decided BELOW too early
 * for large {@code lambda}. This implementation computes the exact safe bound {@code boundX =
 * e^lambda} itself (the value the upstream helper's own contract demands: "boundX must be
 * e^{|x|}"), so {@code lambda > ln(3)} is handled soundly, at the cost of more Taylor iterations
 * — still capped at upstream's 1000 shared iterations, after which the current order is treated
 * as not-below, exactly as upstream's {@code maxN} stop does.
 */
public final class PerasLs {

  /** 34 significant decimal digits, the {@code Digits34} precision. */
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
    BigDecimal normalized =
        new BigDecimal(natural).divide(new BigDecimal(PerasBls.SIGNATURE_NATURAL_MAX), MC_34);
    return localSortitionNumSeats(
        nonPersistentCommitteeSize, totalNonPersistentStake, voterStake, normalized);
  }

  /**
   * The number of non-persistent seats for an already-normalized VRF output in {@code [0, 1]}.
   */
  public static long localSortitionNumSeats(
      long nonPersistentCommitteeSize,
      BigInteger totalNonPersistentStake,
      BigInteger voterStake,
      BigDecimal normalizedVrfOutput) {
    Objects.requireNonNull(totalNonPersistentStake, "totalNonPersistentStake");
    Objects.requireNonNull(voterStake, "voterStake");
    Objects.requireNonNull(normalizedVrfOutput, "normalizedVrfOutput");
    if (nonPersistentCommitteeSize < 0
        || totalNonPersistentStake.signum() < 0
        || voterStake.signum() < 0) {
      throw new IllegalArgumentException("local sortition sizes and stakes must be non-negative");
    }
    if (normalizedVrfOutput.signum() < 0 || normalizedVrfOutput.compareTo(BigDecimal.ONE) > 0) {
      throw new IllegalArgumentException(
          "normalized VRF output must lie in [0, 1]: " + normalizedVrfOutput);
    }
    // No stake, no seats (upstream's first guard; also avoids a zero denominator).
    if (voterStake.signum() == 0 || totalNonPersistentStake.signum() == 0) {
      return 0;
    }
    BigDecimal lambda =
        new BigDecimal(nonPersistentCommitteeSize)
            .multiply(new BigDecimal(voterStake), MC_34)
            .divide(new BigDecimal(totalNonPersistentStake), MC_34);
    if (lambda.signum() <= 0) {
      return 0;
    }
    return expectedSeats(lambda, normalizedVrfOutput);
  }

  /**
   * The Poisson expected-seat count (upstream {@code expectedSeats}): walk the orders
   * {@code o_1 = n/lambda}, {@code o_k = k * o_{k-1} / lambda} against {@code e^-lambda} and
   * return the 0-based index of the first order not certainly below it, or {@code 0} when every
   * order is below (upstream's {@code fromMaybe 0}).
   */
  static long expectedSeats(BigDecimal lambda, BigDecimal normalizedVrf) {
    BigDecimal boundX = exp(lambda); // e^{|x|} for x = -lambda; the tweag#234-safe bound
    TaylorState state =
        new TaylorState(0, lambda.negate(), lambda.negate(), BigDecimal.ONE, BigDecimal.ONE);
    BigDecimal order = normalizedVrf.divide(lambda, MC_34);
    long index = 0;
    while (true) {
      TaylorStep step = decideOne(state, order, boundX);
      if (step instanceof TaylorStep.Stop) {
        return index;
      }
      state = ((TaylorStep.Below) step).state();
      index++;
      // o_{k+1} = (k+1) * o_k / lambda, with k = index (1-based count so far) + 1.
      BigDecimal kPlusOne = BigDecimal.valueOf(index + 1);
      order = kPlusOne.multiply(order, MC_34).divide(lambda, MC_34);
      if (index > MAX_TAYLOR_ITERATIONS) {
        // Defensive: the shared Taylor state stops by itself at MAX_TAYLOR_ITERATIONS, so this
        // is unreachable in practice; never loop unboundedly on adversarial inputs.
        return index;
      }
    }
  }

  /**
   * The shared Taylor state for {@code e^x} (upstream {@code goList}/{@code decideOne}):
   * iteration {@code n}, the fixed {@code x}, the current term {@code err}, the partial sum
   * {@code acc} and the {@code divisor} of the next term.
   */
  record TaylorState(int n, BigDecimal x, BigDecimal err, BigDecimal acc, BigDecimal divisor) {}

  sealed interface TaylorStep permits TaylorStep.Stop, TaylorStep.Below {

    record Stop() implements TaylorStep {}

    record Below(TaylorState state) implements TaylorStep {}
  }

  /**
   * Decide one comparison {@code cmp} against {@code e^x}, advancing the shared Taylor state
   * term by term (upstream {@code decideOne}). Returns {@code Stop} when {@code cmp} is above
   * the expansion (or the iteration cap is reached), else {@code Below} with the advanced state.
   */
  static TaylorStep decideOne(TaylorState state, BigDecimal cmp, BigDecimal boundX) {
    TaylorState current = state;
    while (true) {
      if (current.n() >= MAX_TAYLOR_ITERATIONS) {
        return new TaylorStep.Stop();
      }
      BigDecimal divisorNext = current.divisor().add(BigDecimal.ONE, MC_34);
      BigDecimal accNext = current.acc().add(current.err(), MC_34);
      BigDecimal errNext =
          current.err().multiply(current.x(), MC_34).divide(divisorNext, MC_34);
      BigDecimal errorTerm = errNext.multiply(boundX, MC_34).abs();
      if (cmp.compareTo(accNext.add(errorTerm, MC_34)) >= 0) {
        return new TaylorStep.Stop();
      }
      if (cmp.compareTo(accNext.subtract(errorTerm, MC_34)) < 0) {
        return new TaylorStep.Below(
            new TaylorState(current.n() + 1, current.x(), errNext, accNext, divisorNext));
      }
      current = new TaylorState(current.n() + 1, current.x(), errNext, accNext, divisorNext);
    }
  }

  /**
   * {@code e^v} for {@code v >= 0} by its Taylor series in 34-digit arithmetic, stopping when a
   * term drops below {@code 10^-40} relative to the sum (or at a hard iteration cap). Used for
   * the exact error bound {@code e^lambda}; {@code lambda} is at most the non-persistent
   * committee size, so the series converges comfortably.
   */
  static BigDecimal exp(BigDecimal v) {
    Objects.requireNonNull(v, "v");
    if (v.signum() < 0) {
      throw new IllegalArgumentException("exp helper only supports v >= 0");
    }
    BigDecimal sum = BigDecimal.ONE;
    BigDecimal term = BigDecimal.ONE;
    BigDecimal epsilon = new BigDecimal("1e-40");
    for (int k = 1; k <= 10000; k++) {
      term = term.multiply(v, MC_34).divide(BigDecimal.valueOf(k), MC_34);
      sum = sum.add(term, MC_34);
      if (term.abs().compareTo(sum.abs().multiply(epsilon, MC_34)) < 0) {
        break;
      }
    }
    return sum;
  }
}
