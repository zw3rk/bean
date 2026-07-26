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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (#101 R-FANOUT — successful-serving churn): the parallel body fan-out (#146) must NOT
 * interrupt a <b>losing</b> branch the instant the winner answers. A cold losing branch is
 * typically mid-handshake when a warm peer wins in ~1&nbsp;ms; cutting it off there tears down the
 * half-open connection so that peer <b>never completes a handshake and never pools its mux</b> — so
 * the very next fetch re-dials it, is cut off again, and re-dials forever. Under real serving load
 * this is a self-sustaining {@code terminated LOCAL} dial storm proportional to throughput (defect
 * note {@code lode/reports/2026-07-15-unified-relay-intra-fleet-churn.md}), even though ~98% of
 * fetches succeed — it defeats the #146 mux pool.
 *
 * <p>The fix DEFERS the fan-out's straggler interrupt from "winner-found" to the fetch
 * <b>deadline</b>: a losing branch is left running long enough to finish its handshake and pool its
 * mux (after which every future fetch reuses it — no re-dial), while a genuine straggler (a dead
 * peer still blocked at the deadline) is still interrupted so it cannot linger unbounded.
 */
final class Regression_101_fanout_defers_interrupt_to_deadline {

  /**
   * The winning branch answers immediately; a slower losing branch (well within the deadline) must
   * be allowed to run to completion — modelling a cold sibling finishing its handshake and pooling
   * its mux — not cut off the moment the winner returns.
   */
  @Test
  @Timeout(15)
  void aLosingBranchRunsToCompletionAndIsNotCutOffWhenTheWinnerAnswersEarly() {
    byte[] body = {4, 2};
    AtomicBoolean loserCompleted = new AtomicBoolean(false);
    AtomicBoolean loserInterrupted = new AtomicBoolean(false);
    SwarmBodyFetcher.PeerBodyFetch peers =
        (host, point) -> {
          if (host.equals("fast")) {
            return Optional.of(body); // warm peer wins immediately
          }
          // A cold sibling: it needs ~100 ms to "handshake + pool" before it can answer. It MUST
          // get
          // that time — being interrupted here models the pool-defeating mid-handshake teardown.
          try {
            Thread.sleep(100L);
            loserCompleted.set(true);
          } catch (InterruptedException interrupted) {
            loserInterrupted.set(true);
            Thread.currentThread().interrupt();
          }
          return Optional.of(body);
        };
    // Deadline 800 ms ≫ the loser's 100 ms — so a deadline-deferred interrupt never fires on it.
    SwarmBodyFetcher fetcher =
        new SwarmBodyFetcher(
            () -> List.of("slow", "fast"), peers, 1_000L, 30_000L, System::nanoTime, 800L);

    assertArrayEquals(
        body, fetcher.fetch(Point.at(1L, new byte[] {7})).orElseThrow(), "served by the fast peer");

    // Wait for the losing branch to settle, then assert it COMPLETED (pooled) and was NOT cut off.
    awaitTrue(() -> loserCompleted.get() || loserInterrupted.get(), 5_000L);
    assertTrue(loserCompleted.get(), "the losing branch runs to completion (pools its mux)");
    assertFalse(
        loserInterrupted.get(),
        "the losing branch is NOT interrupted the instant the winner answers (no pool-defeating"
            + " churn)");

    fetcher.close();
  }

  /**
   * The straggler bound must be preserved: a peer still blocked far past the deadline is
   * interrupted near the deadline, not left to linger for its full (here 10 s) block — so a
   * genuinely dead peer can never hold its lease unbounded.
   */
  @Test
  @Timeout(15)
  void aGenuineStragglerIsStillInterruptedNearTheDeadline() {
    AtomicBoolean stragglerInterrupted = new AtomicBoolean(false);
    AtomicLong interruptedAtNanos = new AtomicLong(0L);
    long startNanos = System.nanoTime();
    SwarmBodyFetcher.PeerBodyFetch peers =
        (host, point) -> {
          try {
            Thread.sleep(10_000L); // far past the deadline — a dead/silent peer
          } catch (InterruptedException interrupted) {
            stragglerInterrupted.set(true);
            interruptedAtNanos.set(System.nanoTime());
            Thread.currentThread().interrupt();
          }
          return Optional.empty();
        };
    SwarmBodyFetcher fetcher =
        new SwarmBodyFetcher(() -> List.of("dead"), peers, 1_000L, 30_000L, System::nanoTime, 300L);

    // No peer answers within the 300 ms deadline → fail soft (empty).
    assertTrue(
        fetcher.fetch(Point.at(1L, new byte[] {7})).isEmpty(), "fails soft past the deadline");

    awaitTrue(stragglerInterrupted::get, 5_000L);
    assertTrue(
        stragglerInterrupted.get(), "a straggler blocked past the deadline is still interrupted");
    long elapsedMillis = (interruptedAtNanos.get() - startNanos) / 1_000_000L;
    assertTrue(
        elapsedMillis < 3_000L,
        "the straggler is interrupted near the deadline (was "
            + elapsedMillis
            + " ms), not left to linger");

    fetcher.close();
  }

  /** Spin-wait for {@code cond} up to {@code timeoutMillis}. */
  private static void awaitTrue(java.util.function.BooleanSupplier cond, long timeoutMillis) {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean() && System.nanoTime() < deadline) {
      try {
        Thread.sleep(10L);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }
}
