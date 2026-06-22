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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.MultiPeerFollower;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Regression for #125 (RCA: lode/research/consensus/forge-on-fork-stall.md). bean's chain switch
 * fetched the winning branch's bodies via {@code session.fetchRange} <em>inside</em> {@code
 * selectionMonitor}, bounded only by the 60&nbsp;s mux read timeout. A hung/slow peer thus froze
 * chain selection (and the forge loop) for up to a minute → bean forged on the stale fork
 * (born-orphan, {@code height_battle}, 0 pulls) and reorged exactly as deep as the stall lasted
 * (proof: every {@code [reorg] depth} == its slot span ≤ 60&nbsp;s; depths 18/28/35/79 observed).
 *
 * <p>{@link MultiPeerFollower#withinBudget} bounds that fetch so a dead peer can no longer hold the
 * selection lock for the full mux timeout: on budget expiry it returns empty (→ {@code
 * CANNOT_FETCH}, no switch, retry next tick), releasing the lock fast. This pins the budget
 * behaviour without a network: a hung fetch must return in ≈ the budget, NOT its own duration.
 */
final class Regression_125_reorg_fetch_budget {

  private final ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();

  @AfterEach
  void close() {
    exec.shutdownNow();
  }

  @Test
  void fastFetchReturnsItsValueWithinBudget() {
    Optional<String> r = MultiPeerFollower.withinBudget(() -> Optional.of("chain"), 2_000, exec);
    assertEquals(
        Optional.of("chain"), r, "a fetch that completes inside the budget yields its value");
  }

  @Test
  void hungFetchReturnsEmptyWithinTheBudgetNotItsFullDuration() {
    long budgetMillis = 200;
    long fetchMillis = 60_000; // the 60 s mux timeout — the worst case the orphan proof saw
    long t0 = System.nanoTime();
    Optional<String> r =
        MultiPeerFollower.withinBudget(
            () -> {
              Thread.sleep(fetchMillis);
              return Optional.of("too late");
            },
            budgetMillis,
            exec);
    long elapsedMillis = (System.nanoTime() - t0) / 1_000_000;

    assertTrue(r.isEmpty(), "a hung fetch yields empty → CANNOT_FETCH, no chain switch this tick");
    assertTrue(
        elapsedMillis < 2_000,
        "withinBudget returned in "
            + elapsedMillis
            + " ms — bounded by the budget, NOT the fetch's 60 s; so selectionMonitor is freed fast"
            + " and the adopted tip never freezes (#125)");
  }

  @Test
  void throwingFetchReturnsEmpty() {
    Optional<String> r =
        MultiPeerFollower.withinBudget(
            () -> {
              throw new RuntimeException("relay drop");
            },
            1_000,
            exec);
    assertTrue(r.isEmpty(), "a fetch that throws is treated as a failed fetch (retry next tick)");
  }
}
