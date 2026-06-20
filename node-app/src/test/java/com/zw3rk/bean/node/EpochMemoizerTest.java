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
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/** {@link EpochMemoizer}: compute once per distinct epoch, reuse thereafter. */
final class EpochMemoizerTest {

  @Test
  void computesOncePerEpochAndReusesWithinIt() {
    AtomicInteger calls = new AtomicInteger();
    LongFunction<String> memo =
        EpochMemoizer.memoize(
            epoch -> {
              calls.incrementAndGet();
              return "v" + epoch;
            });

    // Many leadership checks within one epoch ⇒ a single underlying computation.
    for (int i = 0; i < 1000; i++) {
      assertEquals("v1334", memo.apply(1334));
    }
    assertEquals(1, calls.get(), "the expensive function ran exactly once for the epoch");
  }

  @Test
  void recomputesAtEpochBoundaryThenCachesTheNewEpoch() {
    AtomicInteger calls = new AtomicInteger();
    LongFunction<String> memo =
        EpochMemoizer.memoize(
            epoch -> {
              calls.incrementAndGet();
              return "v" + epoch;
            });

    assertEquals("v1334", memo.apply(1334)); // compute
    assertEquals("v1334", memo.apply(1334)); // hit
    assertEquals("v1335", memo.apply(1335)); // boundary ⇒ recompute
    assertEquals("v1335", memo.apply(1335)); // hit
    assertEquals("v1334", memo.apply(1334)); // earlier epoch still cached
    assertEquals(2, calls.get(), "one compute per distinct epoch, no recompute of a seen epoch");
  }

  @Test
  void doesNotCacheNullSoTransientMissesRecompute() {
    // The catch-up edge: while the ledger lags, the distribution is unavailable and the wrapped
    // function returns null. That MUST NOT be cached, else the epoch is poisoned with σ=0. Here
    // epoch 1336 is "unavailable" for its first 3 queries, then becomes available.
    AtomicInteger calls = new AtomicInteger();
    AtomicInteger e1336 = new AtomicInteger();
    LongFunction<String> memo =
        EpochMemoizer.memoize(
            epoch -> {
              calls.incrementAndGet();
              if (epoch == 1336 && e1336.incrementAndGet() <= 3) {
                return null; // not available yet
              }
              return "v" + epoch;
            });

    assertNull(memo.apply(1336)); // miss → not cached
    assertNull(memo.apply(1336)); // recomputed (still unavailable)
    assertNull(memo.apply(1336)); // recomputed
    assertEquals("v1336", memo.apply(1336)); // now available → computed + cached
    assertEquals("v1336", memo.apply(1336)); // cache hit
    assertEquals(
        4, calls.get(), "3 transient misses recomputed, then one real compute, then cached");
  }

  @Test
  void distinctMemoizersAreIndependent() {
    AtomicInteger a = new AtomicInteger();
    AtomicInteger b = new AtomicInteger();
    LongFunction<Integer> ma = EpochMemoizer.memoize(e -> a.incrementAndGet());
    LongFunction<Integer> mb = EpochMemoizer.memoize(e -> b.incrementAndGet());
    ma.apply(1);
    ma.apply(1);
    mb.apply(1);
    assertEquals(1, a.get());
    assertEquals(1, b.get(), "each memoizer (e.g. per pool) keeps its own cache");
  }
}
