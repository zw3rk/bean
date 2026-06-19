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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.FixedPoint;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link FaCommittee}: the Fait-Accompli persistent/non-persistent committee split,
 * ported from ouroboros-leios {@code crypto-benchmarks.rs/src/fait_accompli.rs}.
 */
final class FaCommitteeTest {

  /** A distinct 28-byte pool id seeded by {@code n}. */
  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    b[0] = (byte) n;
    b[1] = (byte) (n >> 8);
    return b;
  }

  private static List<PoolStake> uniform(int count, long stake) {
    List<PoolStake> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      out.add(new PoolStake(pool(i), stake));
    }
    return out;
  }

  @Test
  void rejectsNonPositiveTargetSize() {
    assertThrows(IllegalArgumentException.class, () -> FaCommittee.select(uniform(3, 100), 0));
    assertThrows(IllegalArgumentException.class, () -> FaCommittee.select(uniform(3, 100), -1));
  }

  @Test
  void emptyAndZeroStakeDistributionsYieldNoVoters() {
    FaCommittee.Result empty = FaCommittee.select(List.of(), 10);
    assertTrue(empty.persistent().isEmpty());
    assertTrue(empty.nonPersistent().isEmpty());
    assertEquals(0, empty.nonPersistentStake().signum());

    FaCommittee.Result zero = FaCommittee.select(uniform(5, 0), 10);
    assertTrue(zero.persistent().isEmpty(), "zero-stake pools never enter the committee");
    assertTrue(zero.nonPersistent().isEmpty());
  }

  @Test
  void rejectsDuplicatePoolIds() {
    List<PoolStake> dup = List.of(new PoolStake(pool(1), 100), new PoolStake(pool(1), 200));
    assertThrows(IllegalArgumentException.class, () -> FaCommittee.select(dup, 10));
  }

  @Test
  void aDominantWhaleBecomesTheSolePersistentVoter() {
    // One whale (10000) + 100 small pools (1 each), target n=10. fa_test(1) fails (the whale is too
    // big to sample), fa_test(2) holds ⇒ i_star=2 ⇒ exactly the whale is persistent; the 100 tail
    // pools are non-persistent, each holding 1/100 of the non-persistent stake (rho_star = 100).
    List<PoolStake> dist = new ArrayList<>();
    dist.add(new PoolStake(pool(999), 10_000));
    for (int i = 0; i < 100; i++) {
      dist.add(new PoolStake(pool(i), 1));
    }

    FaCommittee.Result r = FaCommittee.select(dist, 10);

    assertEquals(1, r.persistent().size(), "only the whale is persistent");
    assertEquals(0, r.persistent().get(0).voterId(), "first persistent_voter_id is 0");
    assertEquals(BigInteger.valueOf(10_000), r.persistent().get(0).stake());

    assertEquals(100, r.nonPersistent().size());
    assertEquals(BigInteger.valueOf(100), r.nonPersistentStake(), "rho_star = total tail stake");

    // Every tail fraction is 1/100, and they sum to exactly 1 (0.01 is exact in 34-dp fixed point).
    FixedPoint hundredth = FixedPoint.ofRational(BigInteger.ONE, BigInteger.valueOf(100));
    FixedPoint sum = FixedPoint.ZERO;
    for (FaCommittee.NonPersistent np : r.nonPersistent()) {
      assertEquals(0, np.stakeFraction().compareTo(hundredth), "each tail pool holds 1/100");
      sum = sum.add(np.stakeFraction());
    }
    assertEquals(0, sum.compareTo(FixedPoint.ONE), "non-persistent fractions sum to 1");
  }

  @Test
  void fewUniformPoolsAreMostlyPersistent() {
    // With as many target seats as pools and uniform stake, sampling cannot represent them, so the
    // split is deterministic: 3 uniform pools, n=3 ⇒ i_star=3 ⇒ 2 persistent, 1 non-persistent
    // (which alone holds the whole non-persistent stake, fraction 1).
    FaCommittee.Result r = FaCommittee.select(uniform(3, 100), 3);

    assertEquals(2, r.persistent().size());
    assertEquals(
        List.of(0, 1), r.persistent().stream().map(FaCommittee.Persistent::voterId).toList());
    assertEquals(1, r.nonPersistent().size());
    assertEquals(BigInteger.valueOf(100), r.nonPersistentStake());
    assertEquals(0, r.nonPersistent().get(0).stakeFraction().compareTo(FixedPoint.ONE));
  }

  @Test
  void targetExceedingPoolCountMakesEveryPoolPersistent() {
    // n far larger than the pool count: no fa_test passes within the active pools ⇒ every pool is
    // persistent and there are no sortition candidates.
    FaCommittee.Result r = FaCommittee.select(uniform(4, 100), 1000);
    assertEquals(4, r.persistent().size());
    assertTrue(r.nonPersistent().isEmpty());
    assertEquals(0, r.nonPersistentStake().signum());
  }

  @Test
  void persistentVotersAreOrderedByStakeDescending() {
    List<PoolStake> dist =
        List.of(
            new PoolStake(pool(1), 50), new PoolStake(pool(2), 300), new PoolStake(pool(3), 100));
    FaCommittee.Result r = FaCommittee.select(dist, 10);
    // Whatever the cutoff, the persistent prefix is sorted by descending stake with 0-based ids.
    List<FaCommittee.Persistent> p = r.persistent();
    for (int i = 1; i < p.size(); i++) {
      assertTrue(p.get(i - 1).stake().compareTo(p.get(i).stake()) >= 0, "descending stake");
      assertEquals(i, p.get(i).voterId());
    }
  }
}
