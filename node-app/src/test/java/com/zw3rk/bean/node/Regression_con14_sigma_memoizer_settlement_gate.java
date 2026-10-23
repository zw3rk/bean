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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * CON-14: the producer's per-epoch σ memoizer cached the first non-empty {@code
 * poolDistributionForEpoch} answer — but the tracker answers epoch {@code e} from the unsettled
 * {@code mark} as soon as the fold crosses into {@code e - 1}, so a boundary-crossing reorg could
 * leave the memoizer poisoned with pre-reorg stake for the rest of the epoch. Answers are now
 * cached only once {@code epoch <= leadershipSettledEpoch()}; anything earlier serves the live
 * answer every slot without caching it until it settles (returning null there would starve the
 * producer — the forge maps null to ZERO — whenever an epoch is unsettled).
 */
final class Regression_con14_sigma_memoizer_settlement_gate {

  private static byte[] poolId(int n) {
    byte[] b = new byte[28];
    b[27] = (byte) n;
    return b;
  }

  /** A controllable distribution source: fixed content, controllable frontier, counted lookups. */
  private static final class FakeDistributions implements PoolDistributionSource {
    final AtomicLong settledEpoch = new AtomicLong(Long.MIN_VALUE);
    final AtomicInteger lookups = new AtomicInteger();
    volatile long numerator = 1;
    volatile long denominator = 4;

    @Override
    public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
      lookups.incrementAndGet();
      byte[] pid = poolId(7);
      PoolDistribution.PoolStake stake =
          new PoolDistribution.PoolStake(pid, new byte[32], numerator, denominator, 1_000L);
      return Optional.of(new PoolDistribution(List.of(stake), 4_000L));
    }

    @Override
    public long leadershipSettledEpoch() {
      return settledEpoch.get();
    }
  }

  private static String hex7() {
    return java.util.HexFormat.of().formatHex(poolId(7));
  }

  @Test
  @DisplayName("CON-14: an unsettled epoch serves the live answer every slot, never memoized")
  void unsettledEpochNeverMemoized() {
    FakeDistributions dist = new FakeDistributions();
    dist.settledEpoch.set(4); // epoch 5 is still mark: re-orgable
    LongFunction<Ratio> sigma = ProducerWiring.memoizedSigmaForPool(dist, hex7());

    // Live ratio (never null: null would starve the producer via the caller's null→ZERO map);
    // the point is the lookup runs every time instead of serving a frozen first answer.
    assertEquals(Ratio.of(1, 4), sigma.apply(5));
    assertEquals(Ratio.of(1, 4), sigma.apply(5));
    assertEquals(Ratio.of(1, 4), sigma.apply(5));
    assertEquals(
        3, dist.lookups.get(), "an unsettled answer must be recomputed on every call (pre-fix: 1)");
  }

  @Test
  @DisplayName("CON-14: a settled epoch is computed once, then served from the memo")
  void settledEpochMemoizedOnce() {
    FakeDistributions dist = new FakeDistributions();
    dist.settledEpoch.set(5); // epoch 5 is settled: immutable
    LongFunction<Ratio> sigma = ProducerWiring.memoizedSigmaForPool(dist, hex7());

    assertEquals(Ratio.of(1, 4), sigma.apply(5));
    assertEquals(Ratio.of(1, 4), sigma.apply(5));
    assertEquals(1, dist.lookups.get(), "a settled answer is computed exactly once");
  }

  @Test
  @DisplayName("CON-14: settling later picks up the post-reorg distribution, then pins it")
  void settleAfterReorgPicksUpNewSnapshot() {
    FakeDistributions dist = new FakeDistributions();
    dist.settledEpoch.set(4); // epoch 5 from the pre-reorg mark
    LongFunction<Ratio> sigma = ProducerWiring.memoizedSigmaForPool(dist, hex7());

    assertEquals(Ratio.of(1, 4), sigma.apply(5)); // pre-reorg live mark
    // A boundary-crossing reorg replaces the mark before it settles.
    dist.numerator = 1;
    dist.denominator = 8;
    assertEquals(Ratio.of(1, 8), sigma.apply(5), "unsettled answers track the live mark, uncached");

    dist.settledEpoch.set(5); // the (new) mark settles: now it must pin
    assertEquals(Ratio.of(1, 8), sigma.apply(5));
    assertEquals(3, dist.lookups.get(), "settling pins with exactly one settled compute");
    dist.numerator = 1;
    dist.denominator = 2; // any later change must NOT leak into the memo
    assertEquals(Ratio.of(1, 8), sigma.apply(5), "a settled answer is immutable");
    assertEquals(3, dist.lookups.get(), "a settled answer serves from the memo");
  }

  @Test
  @DisplayName("CON-14: an empty distribution still never memoizes a miss")
  void emptyDistributionNeverMemoized() {
    PoolDistributionSource empty =
        new PoolDistributionSource() {
          final AtomicInteger lookups = new AtomicInteger();

          @Override
          public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
            lookups.incrementAndGet();
            return Optional.empty();
          }

          @Override
          public long leadershipSettledEpoch() {
            return Long.MAX_VALUE;
          }
        };
    LongFunction<Ratio> sigma = ProducerWiring.memoizedSigmaForPool(empty, hex7());
    // EpochMemoizer never caches null: the miss recomputes (the outer sigmaForEpoch maps it to 0).
    assertEquals(null, sigma.apply(9));
    assertEquals(null, sigma.apply(9));
  }
}
