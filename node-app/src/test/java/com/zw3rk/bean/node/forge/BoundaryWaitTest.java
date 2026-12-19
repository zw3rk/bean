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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The shared precise wake (#71) the forge loop and the Leios vote wake both use: sleep to the
 * spin window before the target, spin the rest, and never return before the target.
 */
final class BoundaryWaitTest {

  /** A hand-driven clock: sleeping advances it, each spin step advances it by 1 ms. */
  private static final class StepClock implements LoopClock {
    long nowMillis;
    final List<Long> sleeps = new ArrayList<>();
    int spins;

    StepClock(long nowMillis) {
      this.nowMillis = nowMillis;
    }

    @Override
    public Instant now() {
      return Instant.ofEpochMilli(nowMillis);
    }

    @Override
    public long nanoTime() {
      return nowMillis * 1_000_000L;
    }

    @Override
    public void sleepMillis(long millis) {
      sleeps.add(millis);
      nowMillis += millis;
    }

    @Override
    public void onSpinWait() {
      spins++;
      nowMillis++;
    }
  }

  @Test
  @DisplayName("(+) spin: sleep to the spin window, then spin to the target exactly")
  void sleepsThenSpinsToTheTarget() throws InterruptedException {
    StepClock clock = new StepClock(0);
    BoundaryWait.await(true, 15, Instant.ofEpochMilli(1000), clock);
    assertEquals(List.of(985L), clock.sleeps);
    assertEquals(15, clock.spins);
    assertEquals(1000, clock.nowMillis, "returns at the target, not before it");
  }

  @Test
  @DisplayName("(-) a target already past returns at once, without sleeping or spinning")
  void pastTargetReturnsAtOnce() throws InterruptedException {
    StepClock clock = new StepClock(2000);
    BoundaryWait.await(true, 15, Instant.ofEpochMilli(1000), clock);
    assertTrue(clock.sleeps.isEmpty());
    assertEquals(0, clock.spins);
  }

  @Test
  @DisplayName("(+) the system-clock entry point never returns before the target")
  void spinUntilNeverReturnsEarly() throws InterruptedException {
    Instant target = Instant.now().plusMillis(40);
    BoundaryWait.spinUntil(target, BoundaryWait.DEFAULT_SPIN_PRE_BOUNDARY_MILLIS);
    assertFalse(Instant.now().isBefore(target));
  }
}
