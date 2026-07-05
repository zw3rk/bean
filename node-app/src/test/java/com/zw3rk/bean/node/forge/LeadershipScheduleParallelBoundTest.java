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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.forge.LeadershipSchedule.PoolLeadershipInputs;
import java.util.List;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The <b>bounded-pool</b> half of forge lever L5 (#136): the parallel schedule sweep must never
 * spawn more workers than the work allows, and its production default must be a small bound — so a
 * build off the forge path can never spike the shared 3-JVM / 8-core darwin-2 box and starve the
 * co-tenant producers' live forge/follow threads. Co-located in the {@code forge} package because
 * it exercises the internal pool seam ({@code partitionSlots}, {@code defaultParallelism}, and the
 * injectable {@code ThreadFactory} overload). The byte-identical-result invariant lives in {@code
 * Regression_136_parallel_schedule_build}.
 */
final class LeadershipScheduleParallelBoundTest {

  private static final Ratio F = Ratio.of(1, 20);

  private static byte[] seed(int b) {
    byte[] s = new byte[SodiumVrf.SEED_SIZE];
    for (int i = 0; i < s.length; i++) {
      s[i] = (byte) (b + i);
    }
    return s;
  }

  private static byte[] nonce(int b) {
    byte[] n = new byte[32];
    for (int i = 0; i < n.length; i++) {
      n[i] = (byte) (b + 3 * i);
    }
    return n;
  }

  private static List<PoolLeadershipInputs> pools() {
    return List.of(
        new PoolLeadershipInputs(SodiumVrf.keypairFromSeed(seed(10)).secretKey(), Ratio.of(1, 2)),
        new PoolLeadershipInputs(SodiumVrf.keypairFromSeed(seed(90)).secretKey(), Ratio.of(1, 3)));
  }

  @Test
  void theProductionDefaultParallelismIsBoundedSmallForTheSharedBox() {
    int def = LeadershipSchedule.defaultParallelism();
    assertTrue(def >= 1, "at least one worker");
    assertTrue(
        def <= LeadershipSchedule.MAX_SWEEP_THREADS,
        "bounded by the small hard cap so a build can't saturate the shared box: " + def);
    assertTrue(
        def <= Runtime.getRuntime().availableProcessors(), "never more workers than cores: " + def);
  }

  @Test
  void theSweepNeverSpawnsMoreThreadsThanTheWorkAllows() {
    byte[] eta = nonce(5);
    AtomicInteger created = new AtomicInteger();
    ThreadFactory counting =
        r -> {
          created.incrementAndGet();
          Thread t = new Thread(r, "test-sweep-" + created.get());
          t.setDaemon(true);
          return t;
        };
    // Request an absurd worker count over a tiny slot range: the fixed pool is sized to the chunk
    // count, which caps at the slot count (8), never the requested 1000 — i.e. the sweep can never
    // spawn unbounded threads no matter what parallelism it is handed.
    LeadershipSchedule.compute(7, 0, 8, eta, F, pools(), 1000, counting);
    assertTrue(created.get() <= 8, "capped at the slot count, not the request: " + created.get());
    assertTrue(created.get() < 1000, "never spawns the (unbounded) requested worker count");
  }

  @Test
  void aSingleWorkerRunsInlineAndSpawnsNoThreads() {
    byte[] eta = nonce(6);
    AtomicInteger created = new AtomicInteger();
    ThreadFactory counting =
        r -> {
          created.incrementAndGet();
          return new Thread(r);
        };
    // parallelism=1 ⇒ inline on the caller thread, no pool at all (the single-threaded reference).
    LeadershipSchedule.compute(7, 0, 200, eta, F, pools(), 1, counting);
    assertEquals(0, created.get(), "a 1-worker build must not spawn any pool thread");
  }

  @Test
  void partitionSlotsIsBoundedContiguousAndCovering() {
    long[][] parts = LeadershipSchedule.partitionSlots(100, 100 + 4321, 4);
    assertEquals(4, parts.length, "exactly the requested number of parts for a large range");
    assertEquals(100, parts[0][0], "first chunk starts at from");
    assertEquals(100 + 4321, parts[parts.length - 1][1], "last chunk ends at to");
    for (int i = 1; i < parts.length; i++) {
      assertEquals(parts[i - 1][1], parts[i][0], "chunks are contiguous and disjoint");
    }
    // Never more chunks than slots — a huge request can't explode the task/thread count.
    assertTrue(
        LeadershipSchedule.partitionSlots(0, 3, 1000).length <= 3, "chunk count capped at slots");
    assertEquals(0, LeadershipSchedule.partitionSlots(5, 5, 4).length, "empty range ⇒ no chunks");
  }
}
