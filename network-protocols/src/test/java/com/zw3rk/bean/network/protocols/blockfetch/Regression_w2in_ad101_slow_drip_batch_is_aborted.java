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
package com.zw3rk.bean.network.protocols.blockfetch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * AD101: the 60 s deadline is per message, so a server dripping one block every few seconds held
 * its growing share of the shared in-flight budget forever. A whole-batch throughput floor aborts
 * it (the finally releases the reservation).
 */
final class Regression_w2in_ad101_slow_drip_batch_is_aborted {

  private static final long LIMIT = 1L << 30;

  /** A source of StartBatch, {@code blocks} blocks of {@code size} bytes, then BatchDone. */
  private static Supplier<BlockFetchMessage> batch(int blocks, int size) {
    Deque<BlockFetchMessage> q = new ArrayDeque<>();
    q.add(new BlockFetchMessage.StartBatch());
    for (int i = 0; i < blocks; i++) {
      q.add(new BlockFetchMessage.Block(new byte[size]));
    }
    q.add(new BlockFetchMessage.BatchDone());
    return q::removeFirst;
  }

  /** A clock that advances {@code stepNanos} on every read. */
  private static java.util.function.LongSupplier clock(long stepNanos) {
    long[] now = {0};
    return () -> now[0] += stepNanos;
  }

  @Test
  void dripBatchIsAbortedAndTheBudgetReturnsToZero() {
    // (-) and AD101 regression: 100-byte blocks, 59 s apart.
    FetchInflightBudget budget = new FetchInflightBudget(LIMIT);
    ProtocolException e =
        assertThrows(
            ProtocolException.class,
            () ->
                BlockFetchClient.collectDetailed(
                    batch(50, 100), 1000, budget, clock(59_000_000_000L)));
    assertTrue(e.getMessage().contains("minimum throughput"), e.getMessage());
    assertTrue(budget.tryReserve(LIMIT), "every reserved byte was released");
  }

  @Test
  void honestLargeBatchWithinTheFloorPasses() {
    // (+) 1 MiB blocks, 1 s apart: far above the floor, however long the batch runs.
    FetchInflightBudget budget = new FetchInflightBudget(LIMIT);
    var result =
        BlockFetchClient.collectDetailed(batch(200, 1 << 20), 1000, budget, clock(1_000_000_000L));
    assertEquals(200, result.blocks().size());
  }

  @Test
  void shortBatchesAreNeverJudgedBeforeTheGrace() {
    // (+) a slow start inside the grace window is not an abort.
    FetchInflightBudget budget = new FetchInflightBudget(LIMIT);
    var result =
        BlockFetchClient.collectDetailed(batch(1, 100), 10, budget, clock(30_000_000_000L));
    assertEquals(1, result.blocks().size());
  }
}
