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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The per-epoch memo of the parity harness' live pool distribution: a settled epoch is asked of the
 * tracker once, an unsettled epoch and an unanswered epoch are asked every time, and the frontier
 * and the current epoch are the tracker's own.
 */
final class Regression_fs_w3_parity_distribution_cache {

  private static final class Source implements PoolDistributionSource {
    final AtomicInteger calls = new AtomicInteger();
    long frontier;

    @Override
    public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
      calls.incrementAndGet();
      return epoch < 100 ? Optional.of(new PoolDistribution(List.of(), epoch)) : Optional.empty();
    }

    @Override
    public long currentEpoch() {
      return 7;
    }

    @Override
    public long leadershipSettledEpoch() {
      return frontier;
    }
  }

  @Test
  void aSettledEpochIsAskedOnce() {
    Source source = new Source();
    source.frontier = 5;
    var cache = new CatchUpParityComposition.SettledDistributionCache(source);
    Optional<PoolDistribution> first = cache.poolDistributionForEpoch(5);
    assertSame(first.orElseThrow(), cache.poolDistributionForEpoch(5).orElseThrow());
    assertEquals(1, source.calls.get());
  }

  @Test
  void anUnsettledEpochIsAskedEveryTime() {
    Source source = new Source();
    source.frontier = 5;
    var cache = new CatchUpParityComposition.SettledDistributionCache(source);
    cache.poolDistributionForEpoch(6);
    cache.poolDistributionForEpoch(6);
    assertEquals(2, source.calls.get(), "epoch 6 is beyond the settled frontier 5");
    source.frontier = 6;
    cache.poolDistributionForEpoch(6);
    cache.poolDistributionForEpoch(6);
    assertEquals(3, source.calls.get(), "once settled it is asked one more time and then kept");
  }

  @Test
  void anUnansweredEpochIsNeverCachedAndTheFrontierIsTheTrackers() {
    Source source = new Source();
    source.frontier = Long.MAX_VALUE;
    var cache = new CatchUpParityComposition.SettledDistributionCache(source);
    assertTrue(cache.poolDistributionForEpoch(150).isEmpty());
    assertTrue(cache.poolDistributionForEpoch(150).isEmpty());
    assertEquals(2, source.calls.get());
    assertEquals(7, cache.currentEpoch());
    assertEquals(Long.MAX_VALUE, cache.leadershipSettledEpoch());
  }
}
