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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * WFA descending split and LS 34-digit sortition: descending order with the upstream
 * epoch-nonce tie-breaker, persistent-prefix and stake-conservation invariants across stake
 * distributions and target sizes (the upstream {@code WFALS/Conformance.hs} invariant shape),
 * exact persistent-weight / non-persistent-weight arithmetic in both weight modes, and the
 * {@code tweag#234} {@code lambda > ln(3)} case checked against an independent exact-order
 * oracle.
 */
final class PerasWfaLsTest {

  private static PerasWfa.Entry entry(int index, long stake) {
    return new PerasWfa.Entry(
        PerasP1TestSupport.poolId(index),
        BigInteger.valueOf(stake),
        PerasP1TestSupport.publicKey(index % PerasP1TestSupport.STAKES.length));
  }

  @Test
  void sortsDescendingByStake() {
    List<PerasWfa.Entry> shuffled = List.of(entry(2, 100), entry(0, 900), entry(1, 500));
    List<PerasWfa.Entry> sorted = PerasWfa.sortDescending(shuffled, Nonce.NEUTRAL);
    assertEquals(List.of(900L, 500L, 100L), sorted.stream().map(e -> e.stake().longValue()).toList());
  }

  @Test
  void equalStakesUseEpochNonceTieBreakerDeterministically() {
    List<PerasWfa.Entry> equal = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      equal.add(entry(i, 100));
    }
    Nonce nonce = PerasP1TestSupport.epochNonce();
    List<PerasWfa.Entry> first = PerasWfa.sortDescending(equal, nonce);
    List<PerasWfa.Entry> second = PerasWfa.sortDescending(equal, nonce);
    assertEquals(first, second, "same nonce must give the same seat order every time");
    // Independent recomputation of the upstream tie-breaker ordering.
    List<PerasWfa.Entry> oracle = new ArrayList<>(equal);
    oracle.sort(
        (a, b) -> {
          byte[] materialA = concat(nonce.value(), a.poolId());
          byte[] materialB = concat(nonce.value(), b.poolId());
          return compareUnsigned(Blake2b.hash256(materialA), Blake2b.hash256(materialB));
        });
    assertEquals(oracle, first);
    assertEquals(
        PerasWfa.sortDescending(equal, Nonce.NEUTRAL),
        PerasWfa.sortDescending(equal, Nonce.NEUTRAL));
  }

  @Test
  void splitFixtureHasThreePersistentSeatsAtTargetFive() {
    PerasWfa.Split split = PerasWfa.split(PerasP1TestSupport.entries(), PerasP1TestSupport.epochNonce(), 5);
    assertEquals(3, split.persistentCount());
    assertEquals(2, split.nonPersistentCount());
    assertEquals(BigInteger.valueOf(2700), split.persistentStake());
    assertEquals(BigInteger.valueOf(2800), split.nonPersistentStake());
  }

  @Test
  void targetOneGrantsNoPersistentSeatAndLastTargetSeatIsNeverPersistent() {
    PerasWfa.Split targetOne =
        PerasWfa.split(PerasP1TestSupport.entries(), Nonce.NEUTRAL, 1);
    assertEquals(0, targetOne.persistentCount());
    assertEquals(1, targetOne.nonPersistentCount());

    List<PerasWfa.Entry> equal = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      equal.add(entry(i, 100));
    }
    // Seat target-1 has threshold RHS 0, so it can never be persistent: 4 of 5 here.
    PerasWfa.Split allPersistent = PerasWfa.split(equal, Nonce.NEUTRAL, 5);
    assertEquals(4, allPersistent.persistentCount());
    assertEquals(1, allPersistent.nonPersistentCount());
    assertEquals(BigInteger.valueOf(100), allPersistent.nonPersistentStake());
  }

  @Test
  void splitInvariantsHoldAcrossDistributionsAndTargets() {
    Random rng = new Random(42);
    for (int trial = 0; trial < 60; trial++) {
      int pools = 1 + rng.nextInt(30);
      List<PerasWfa.Entry> entries = new ArrayList<>();
      for (int i = 0; i < pools; i++) {
        entries.add(entry(i, rng.nextInt(1001)));
      }
      long positive = entries.stream().filter(e -> e.stake().signum() > 0).count();
      BigInteger total = entries.stream().map(PerasWfa.Entry::stake).reduce(BigInteger.ZERO, BigInteger::add);
      Nonce nonce = rng.nextBoolean() ? Nonce.NEUTRAL : PerasP1TestSupport.epochNonce();
      for (long target = 1; target <= positive; target++) {
        PerasWfa.Split split = PerasWfa.split(entries, nonce, target);
        assertEquals(target, split.persistentCount() + split.nonPersistentCount(), "seat conservation");
        assertEquals(
            total,
            split.persistentStake().add(split.nonPersistentStake()),
            "stake conservation: persistent + non-persistent(candidate) stakes partition the total");
        assertTrue(split.persistentCount() <= Math.min(target, entries.size()));
        // Descending order is preserved in the split output.
        for (int i = 1; i < split.sorted().size(); i++) {
          assertTrue(
              split.sorted().get(i - 1).stake().compareTo(split.sorted().get(i).stake()) >= 0,
              "descending stake order at seat " + i);
        }
        // The first non-persistent seat (when the latch stopped the scan) fails the threshold.
        int firstNonPersistent = (int) split.persistentCount();
        if (firstNonPersistent < split.sorted().size() && split.persistentCount() < entries.size()) {
          PerasWfa.Entry atSeat = split.sorted().get(firstNonPersistent);
          BigInteger cumulative = PerasWfa.cumulativeStakeFrom(split.sorted(), firstNonPersistent);
          assertFalse(
              PerasWfa.isAbovePersistentSeatThreshold(
                  target, firstNonPersistent, atSeat.stake(), cumulative),
              "first non-persistent seat must fail the WFA threshold (target=" + target + ")");
        }
        // Persistent count is monotone non-decreasing in the target size.
        PerasWfa.Split next =
            target < positive ? PerasWfa.split(entries, nonce, target + 1) : null;
        if (next != null) {
          assertTrue(next.persistentCount() >= split.persistentCount());
        }
      }
    }
  }

  @Test
  void splitRejectsEmptyAndUnderSizedDistributions() {
    assertThrows(IllegalArgumentException.class, () -> PerasWfa.split(List.of(), Nonce.NEUTRAL, 1));
    // L-3: a zero target committee size is refused, as is a non-descending input order.
    assertThrows(
        IllegalArgumentException.class,
        () -> PerasWfa.split(PerasP1TestSupport.entries(), Nonce.NEUTRAL, 0));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            PerasWfa.split(
                List.of(entry(2, 100), entry(0, 900), entry(1, 500)), 2));
    List<PerasWfa.Entry> onePositive = List.of(entry(0, 100), entry(1, 0));
    assertThrows(
        IllegalArgumentException.class, () -> PerasWfa.split(onePositive, Nonce.NEUTRAL, 2));
    assertThrows(
        IllegalArgumentException.class,
        () -> PerasCommittee.of(1, Nonce.NEUTRAL, List.of(entry(0, 100), entry(0, 50)), 1));
  }

  @Test
  void committeeSeatsWeightsAndPoolJoin() {
    PerasCommittee committee = PerasP1TestSupport.committee();
    assertEquals(10, committee.size());
    assertEquals(3, committee.persistentCount());
    assertEquals(2, committee.nonPersistentCount());
    assertEquals(BigInteger.valueOf(5500), committee.totalStake());
    assertTrue(committee.isPersistent(0) && committee.isPersistent(2));
    assertFalse(committee.isPersistent(3));
    assertArrayEquals(PerasP1TestSupport.poolId(0), committee.seat(0).get().poolId());
    assertTrue(committee.seatByPoolId(PerasP1TestSupport.poolId(9)).isPresent());
    assertTrue(committee.seat(10).isEmpty());
    assertTrue(committee.seat(-1).isEmpty());
    // Persistent weight: stake / total.
    assertEquals(PerasRational.of(2, 11), committee.persistentWeight(0));
    // SPEC_MODEL non-persistent weight for 2 won seats: 2 * (2800/2) / 5500 = 28/55.
    assertEquals(PerasRational.of(28, 55), committee.nonPersistentWeight(3, 2));
    // UPSTREAM_BUG_COMPAT (WFALS.hs:542-545): 2 * 700 / 2800 / 5500 = 1/11000.
    PerasCommittee buggy =
        PerasP1TestSupport.committee(NonPersistentWeightMode.UPSTREAM_BUG_COMPAT);
    assertEquals(PerasRational.of(1, 11000), buggy.nonPersistentWeight(3, 2));
    assertEquals(PerasRational.ZERO, committee.nonPersistentWeight(3, 0));
    assertThrows(IllegalArgumentException.class, () -> committee.persistentWeight(3));
    assertThrows(IllegalArgumentException.class, () -> committee.nonPersistentWeight(0, 1));
  }

  @Test
  void lsZeroStakeAndZeroCommitteeGiveNoSeats() {
    assertEquals(
        0,
        PerasLs.localSortitionNumSeats(
            2, BigInteger.valueOf(2800), BigInteger.ZERO, new BigDecimal("0.01")));
    assertEquals(
        0,
        PerasLs.localSortitionNumSeats(
            0, BigInteger.valueOf(2800), BigInteger.valueOf(700), new BigDecimal("0.01")));
    assertEquals(
        0,
        PerasLs.localSortitionNumSeats(
            2, BigInteger.ZERO, BigInteger.valueOf(700), new BigDecimal("0.01")));
  }

  @Test
  void lsSeatsAreMonotoneNonIncreasingInNormalizedOutput() {
    long previous = Long.MAX_VALUE;
    for (int percent = 0; percent <= 99; percent++) {
      long seats =
          PerasLs.localSortitionNumSeats(
              10,
              BigInteger.valueOf(1000),
              BigInteger.valueOf(500),
              BigDecimal.valueOf(percent).divide(BigDecimal.valueOf(100)));
      assertTrue(seats <= previous, "seats must not grow with the normalized output");
      previous = seats;
    }
  }

  @Test
  void lsHandlesLambdaAboveLn3AgainstExactOracle() {
    // lambda = 10 * 500 / 1000 = 5 > ln(3): upstream's boundX=3 is unsound here (tweag#234);
    // the exact expected-seat count is the first order not below e^-lambda.
    long actual =
        PerasLs.localSortitionNumSeats(
            10,
            BigInteger.valueOf(1000),
            BigInteger.valueOf(500),
            new BigDecimal("0.5"));
    assertEquals(exactExpectedSeats(new BigDecimal("5"), new BigDecimal("0.5")), actual);
    // A small output at the same lambda wins several seats, still matching the exact oracle
    // (this is the regime where upstream's boundX = 3 understates the Taylor error).
    long smallOutput =
        PerasLs.localSortitionNumSeats(
            10,
            BigInteger.valueOf(1000),
            BigInteger.valueOf(500),
            new BigDecimal("0.001"));
    assertEquals(exactExpectedSeats(new BigDecimal("5"), new BigDecimal("0.001")), smallOutput);
    assertTrue(smallOutput > 0, "lambda=5 with a tiny output must win seats");
    // A very large lambda terminates promptly: the first order (0.001/900) is already far
    // above e^-900, so the exact first-non-below index is 0.
    long largeLambda =
        PerasLs.localSortitionNumSeats(
            900,
            BigInteger.valueOf(1000),
            BigInteger.valueOf(1000),
            new BigDecimal("0.001"));
    assertEquals(0, largeLambda);
  }

  @Test
  void lsWithZeroOutputMatchesUpstreamCapBehavior() {
    // H-1 regression: upstream LS.hs has an infinite order list, so fromMaybe 0 never triggers.
    // For u = 0 every order is 0 (below e^-lambda) until the shared Taylor budget reaches
    // maxN=1000, where decideOne stops and returns the current index: 998 at lambda=1 and 802
    // at lambda=50. (The exact-math oracle has no first-non-below order for u = 0, so these
    // cap-determined values are asserted literally, not via the oracle.)
    assertEquals(
        998,
        PerasLs.localSortitionNumSeats(
            1, BigInteger.ONE, BigInteger.ONE, BigDecimal.ZERO));
    assertEquals(
        802,
        PerasLs.localSortitionNumSeats(
            50, BigInteger.valueOf(100), BigInteger.valueOf(100), BigDecimal.ZERO));
    // A small positive output at lambda=50 is still far above e^-50 at the first order: 0 seats.
    long small =
        PerasLs.localSortitionNumSeats(
            50, BigInteger.valueOf(100), BigInteger.valueOf(100), new BigDecimal("0.001"));
    assertEquals(exactExpectedSeats(new BigDecimal("50"), new BigDecimal("0.001")), small);
  }

  @Test
  void lsAtLambda50CancellationBandStraddlesThreshold() {
    // The real lambda=50 cancellation band: the first order o_1 = u/50 crosses e^-50 at
    // u = 50 * e^-50 ~= 9.64e-21. Above it the first order is already not below (0 seats);
    // below it some later order is the first non-below (> 0 seats). This is the regime where
    // floating-point BigDecimal(MC_34) drowned e^-50 (~1.9e-22) in ~1e-13 rounding noise.
    BigInteger hundred = BigInteger.valueOf(100);
    assertEquals(
        0,
        PerasLs.localSortitionNumSeats(50, hundred, hundred, new BigDecimal("1e-15")));
    assertEquals(
        0,
        PerasLs.localSortitionNumSeats(50, hundred, hundred, new BigDecimal("9.7e-21")));
    long belowThreshold =
        PerasLs.localSortitionNumSeats(50, hundred, hundred, new BigDecimal("9e-21"));
    assertTrue(belowThreshold > 0, "u = 9e-21 is below 50*e^-50, so later orders win seats");
    assertEquals(
        exactExpectedSeats(new BigDecimal("50"), new BigDecimal("9.7e-21")),
        PerasLs.localSortitionNumSeats(50, hundred, hundred, new BigDecimal("9.7e-21")));
  }

  @Test
  void lsBigDecimalOverloadRejectsOutputAboveOneBeforeFlooring() {
    // 1 + 10^-35 floors to exactly 1 in FixedPoint E34; the BigDecimal overload must reject it
    // on the unconverted decimal instead of silently flooring.
    BigDecimal justAboveOne = BigDecimal.ONE.add(new BigDecimal("1e-35"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            PerasLs.localSortitionNumSeats(
                1, BigInteger.ONE, BigInteger.ONE, justAboveOne));
  }

  @Test
  void lsDustLambdaUnderflowsToZeroInFixedPoint() {
    // H-1: lambda = 1 * 1 / 10^35 = 10^-35 < 10^-34 underflows to FixedPoint ZERO (upstream
    // fromRational behaviour), so the voter wins no seats regardless of the output.
    long actual =
        PerasLs.localSortitionNumSeats(
            1, BigInteger.TEN.pow(35), BigInteger.ONE, BigDecimal.ZERO);
    assertEquals(0, actual);
    long actualLargeOutput =
        PerasLs.localSortitionNumSeats(
            1, BigInteger.TEN.pow(35), BigInteger.ONE, BigDecimal.ONE);
    assertEquals(0, actualLargeOutput);
  }

  /**
   * Independent oracle: {@code e^-lambda} by its own Taylor series at higher precision, then
   * the first 1-based order {@code n*k!/lambda^k} that is {@code >= e^-lambda}; the seat count
   * is its 0-based index.
   */
  private static long exactExpectedSeats(BigDecimal lambda, BigDecimal normalized) {
    MathContext mc = new MathContext(60, RoundingMode.HALF_EVEN);
    BigDecimal x = lambda.negate();
    BigDecimal sum = BigDecimal.ONE;
    BigDecimal term = BigDecimal.ONE;
    for (int k = 1; k <= 10000; k++) {
      term = term.multiply(x, mc).divide(BigDecimal.valueOf(k), mc);
      sum = sum.add(term, mc);
      if (term.abs().compareTo(new BigDecimal("1e-55")) < 0) {
        break;
      }
    }
    BigDecimal order = normalized.divide(lambda, mc);
    for (long k = 1; k <= 10_000; k++) {
      if (order.compareTo(sum) >= 0) {
        return k - 1;
      }
      order = order.multiply(BigDecimal.valueOf(k + 1), mc).divide(lambda, mc);
    }
    // No first-non-below order exists (e.g. normalized = 0): the exact oracle cannot produce
    // upstream's cap-determined count, so fail loudly instead of masking it as 0 seats.
    throw new AssertionError(
        "oracle found no first-non-below order for lambda="
            + lambda
            + ", normalized="
            + normalized);
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  private static int compareUnsigned(byte[] a, byte[] b) {
    for (int i = 0; i < Math.min(a.length, b.length); i++) {
      int cmp = Byte.compareUnsigned(a[i], b[i]);
      if (cmp != 0) {
        return cmp;
      }
    }
    return Integer.compare(a.length, b.length);
  }
}
