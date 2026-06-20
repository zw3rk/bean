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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongFunction;

/**
 * Memoizes a per-epoch function so a value that is <em>constant within an epoch</em> is computed
 * once and reused. The motivating case is the producer's σ (this pool's relative stake): it comes
 * from the epoch's frozen stake snapshot, so it never changes mid-epoch, yet leadership is checked
 * every slot — without this, the ~58 ms pool-distribution aggregation ran ~86 400 times per epoch
 * per pool (measured as 48 % of forge latency). With it, exactly once.
 *
 * <p>Only use this for genuinely epoch-invariant values. Thread-safe; the cache grows by one
 * (small) entry per distinct epoch queried — negligible over a node's lifetime. A {@code null}
 * result is not cached (it would be recomputed), so the wrapped function should return a sentinel
 * (e.g. {@code Ratio.ZERO}) rather than {@code null} for "absent".
 */
public final class EpochMemoizer {

  private EpochMemoizer() {}

  /** Wrap {@code f} so each distinct epoch argument is evaluated at most once. */
  public static <T> LongFunction<T> memoize(LongFunction<T> f) {
    Map<Long, T> cache = new ConcurrentHashMap<>();
    return epoch -> cache.computeIfAbsent(epoch, e -> f.apply(e));
  }
}
