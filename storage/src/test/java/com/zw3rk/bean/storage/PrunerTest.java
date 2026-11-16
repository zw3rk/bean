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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** Tests for the background {@link Pruner}: horizon advance, idempotency, and lifecycle. */
class PrunerTest {

  /** A pruner over a mutable frontier that records every horizon it prunes at. */
  private static final class Harness {
    final AtomicLong frontier = new AtomicLong(0);
    final List<Long> prunedAt = new ArrayList<>();

    Pruner pruner(RetentionPolicy policy, Duration interval) {
      return new Pruner(
          policy,
          frontier::get,
          horizon -> {
            synchronized (prunedAt) {
              prunedAt.add(horizon);
            }
            return 0; // S1 stub: nothing actually removed
          },
          interval);
    }
  }

  @Test
  void archivalNeverPrunes() {
    Harness h = new Harness();
    Pruner p = h.pruner(RetentionPolicy.none(), Duration.ofMillis(1));
    h.frontier.set(1_000_000);
    assertEquals(OptionalLong.empty(), p.tick());
    assertTrue(h.prunedAt.isEmpty(), "archival policy must never call prune");
  }

  @Test
  void prunesAtHorizonWhenFrontierAdvances() {
    Harness h = new Harness();
    Pruner p = h.pruner(RetentionPolicy.ofSlots(100), Duration.ofMillis(1));

    h.frontier.set(1_000);
    assertEquals(OptionalLong.of(900), p.tick(), "horizon = frontier - window");
    h.frontier.set(1_100);
    assertEquals(OptionalLong.of(1_000), p.tick(), "horizon advances with the frontier");

    assertEquals(List.of(900L, 1_000L), h.prunedAt);
  }

  @Test
  void isIdempotentOnAnUnchangedHorizon() {
    Harness h = new Harness();
    Pruner p = h.pruner(RetentionPolicy.ofSlots(100), Duration.ofMillis(1));

    h.frontier.set(1_000);
    assertEquals(OptionalLong.of(900), p.tick());
    assertEquals(OptionalLong.empty(), p.tick(), "no advance ⇒ no second prune");
    assertEquals(OptionalLong.empty(), p.tick());

    assertEquals(List.of(900L), h.prunedAt, "pruned exactly once");
  }

  @Test
  void overWideWindowPrunesNothing() {
    Harness h = new Harness();
    Pruner p = h.pruner(RetentionPolicy.ofSlots(5_000), Duration.ofMillis(1));

    h.frontier.set(1_000); // horizon clamps to 0 ⇒ nothing below slot 0
    assertEquals(OptionalLong.empty(), p.tick());
    h.frontier.set(1_001);
    assertEquals(OptionalLong.empty(), p.tick());

    assertTrue(h.prunedAt.isEmpty());
  }

  @Test
  void neverPrunesAtOrAboveTheCheckpoint() {
    Harness h = new Harness();
    AtomicLong checkpoint = new AtomicLong(600);
    Pruner p =
        new Pruner(
            RetentionPolicy.ofSlots(100),
            h.frontier::get,
            horizon -> {
              synchronized (h.prunedAt) {
                h.prunedAt.add(horizon);
              }
              return 0L;
            },
            checkpoint::get,
            Duration.ofMillis(1));

    h.frontier.set(1_000); // policy horizon = 900, but the checkpoint at 600 caps it
    assertEquals(OptionalLong.of(600), p.tick(), "horizon capped at the checkpoint");
    checkpoint.set(2_000); // checkpoint advances ⇒ the policy window becomes the binding limit
    assertEquals(OptionalLong.of(900), p.tick());

    assertEquals(List.of(600L, 900L), h.prunedAt);
  }

  @Test
  void startLoopPrunesThenStopsOnRunningFalse() throws Exception {
    Harness h = new Harness();
    Pruner p = h.pruner(RetentionPolicy.ofSlots(100), Duration.ofMillis(2));
    h.frontier.set(1_000); // stable frontier ⇒ exactly one prune (horizon 900)

    AtomicBoolean running = new AtomicBoolean(true);
    Thread loop = p.start(running::get);
    // Wait for the first prune (a fixed sleep can end before a loaded 2-vCPU runner schedules the
    // loop at all), then give it time to tick several more times (stable ⇒ idempotent).
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (prunedCount(h) == 0) {
      assertTrue(System.nanoTime() < deadline, "the loop never pruned");
      Thread.sleep(2);
    }
    Thread.sleep(60);
    running.set(false);
    loop.join(2_000);

    assertFalse(loop.isAlive(), "loop must stop when running goes false");
    synchronized (h.prunedAt) {
      assertEquals(List.of(900L), h.prunedAt, "stable frontier ⇒ pruned exactly once");
    }
  }

  private static int prunedCount(Harness h) {
    synchronized (h.prunedAt) {
      return h.prunedAt.size();
    }
  }
}
