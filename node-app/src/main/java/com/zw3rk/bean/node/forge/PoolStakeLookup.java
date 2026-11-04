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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.EpochMemoizer;
import java.util.function.LongFunction;

/** Shared availability, membership, and stake lookup for one producer pool. */
public final class PoolStakeLookup {
  private record Last(long epoch, PoolStakeStatus status) {}

  private final PoolDistributionSource distributions;
  private final String poolIdHex;
  private final LongFunction<PoolStakeStatus> settled;
  private final ThreadLocal<Last> last = new ThreadLocal<>();

  public PoolStakeLookup(PoolDistributionSource distributions, String poolIdHex) {
    this.distributions = distributions;
    this.poolIdHex = poolIdHex;
    this.settled =
        EpochMemoizer.memoize(
            epoch -> {
              var pd = distributions.poolDistributionForEpoch(epoch);
              return pd.map(poolDistribution -> fromDistribution(poolDistribution, poolIdHex))
                  .orElse(null);
            });
  }

  /** Live forge lookup: serves unsettled marks without caching, but memoizes settled answers. */
  public PoolStakeStatus liveStatus(long epoch) {
    boolean isSettled = epoch <= distributions.leadershipSettledEpoch();
    PoolStakeStatus result = isSettled ? settled.apply(epoch) : fromLive(epoch);
    return result == null ? PoolStakeStatus.unavailable() : result;
  }

  /** The producer's σ read; the paired membership query must use {@link #memberFromLastLookup}. */
  public Ratio liveSigma(long epoch) {
    PoolStakeStatus status = liveStatus(epoch);
    last.set(new Last(epoch, status));
    return status.available() ? status.sigma() : null;
  }

  /** Schedule σ read. The settlement frontier is checked before touching the distribution. */
  public Ratio settledSigma(long epoch) {
    if (epoch > distributions.leadershipSettledEpoch()) {
      last.remove();
      return null;
    }
    PoolStakeStatus status = settled.apply(epoch);
    if (status == null) {
      status = PoolStakeStatus.unavailable();
    }
    last.set(new Last(epoch, status));
    return status.available() ? status.sigma() : null;
  }

  /** Membership paired with the immediately preceding σ lookup on this thread and epoch. */
  public Boolean memberFromLastLookup(long epoch) {
    Last observed = last.get();
    last.remove();
    if (observed == null || observed.epoch() != epoch) {
      return null;
    }
    PoolStakeStatus status = observed.status();
    return status.available() ? status.member() : null;
  }

  private PoolStakeStatus fromLive(long epoch) {
    var pd = distributions.poolDistributionForEpoch(epoch);
    return pd.map(poolDistribution -> fromDistribution(poolDistribution, poolIdHex))
        .orElseGet(PoolStakeStatus::unavailable);
  }

  private static PoolStakeStatus fromDistribution(PoolDistribution distribution, String poolIdHex) {
    var pool = distribution.poolForId(poolIdHex);
    return pool == null
        ? PoolStakeStatus.absent()
        : PoolStakeStatus.member(Ratio.of(pool.stakeNumerator(), pool.stakeDenominator()));
  }
}
