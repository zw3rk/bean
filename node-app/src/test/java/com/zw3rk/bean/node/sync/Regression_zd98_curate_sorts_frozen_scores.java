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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

/**
 * ZD98: {@code curate} sorts on scores read once. A scoreboard that changes between reads (fetch
 * workers record into it while the curator runs) must not feed an inconsistent comparator to
 * TimSort, which throws and kills the curator thread.
 */
final class Regression_zd98_curate_sorts_frozen_scores {

  @Test
  void aScoreThatChangesAfterItsFirstReadDoesNotReorderOrBreakTheSort() {
    int n = 200;
    List<String> peers = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      peers.add(String.format("p%03d", i));
    }
    AdaptivePeerPool<String> pool = new AdaptivePeerPool<>(peers);
    Map<String, Integer> reads = new ConcurrentHashMap<>();
    Random noise = new Random(7);
    PeerScoreboard.Stats stalled = new PeerScoreboard.Stats(1.0, 10, 1000, 0);
    List<String> dropped =
        pool.curate(
            p -> {
              // First read: the peer's true score (its index). Every later read: arbitrary noise.
              int seen = reads.merge(p, 1, Integer::sum);
              return seen == 1 ? Integer.parseInt(p.substring(1)) : noise.nextDouble() * 1e6;
            },
            p -> Optional.of(stalled),
            0.5,
            1,
            100,
            0);
    assertEquals(peers, dropped, "every stalled peer dropped, worst (lowest first score) first");
  }
}
