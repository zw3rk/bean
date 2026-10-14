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
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * headerCandidateOrder while fetch workers record must never throw. Bean tooling only (no Haskell
 * rule): a sort whose key changes mid-comparison can raise "Comparison method violates its general
 * contract".
 */
final class FromGenesisHeaderOrderConcurrentTest {

  @Test
  void rankingWhileScoresChangeNeverThrows() throws Exception {
    PeerScoreboard<Integer> sb = new PeerScoreboard<>(0.9);
    int n = 400;
    for (int i = 0; i < n; i++) {
      sb.recordFetch(i, 1_000L * (i + 1), 1_000_000_000L);
    }
    java.util.List<Integer> cands = java.util.stream.IntStream.range(0, n).boxed().toList();
    AtomicBoolean stop = new AtomicBoolean();
    Thread writer =
        new Thread(
            () -> {
              java.util.Random r = new java.util.Random(7);
              while (!stop.get()) {
                int p = r.nextInt(n);
                if (r.nextInt(4) == 0) {
                  sb.recordFailure(p);
                } else {
                  sb.recordFetch(p, 1L + r.nextInt(1_000_000_000), 1_000_000_000L);
                }
              }
            });
    writer.start();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    try {
      for (int i = 0; i < 3_000; i++) {
        try {
          assertEquals(n, FromGenesisSync.headerCandidateOrder(cands, sb, i).size());
        } catch (Throwable t) {
          failure.compareAndSet(null, t);
          break;
        }
      }
    } finally {
      stop.set(true);
      writer.join();
    }
    assertNull(failure.get(), () -> "headerCandidateOrder threw: " + failure.get());
  }
}
