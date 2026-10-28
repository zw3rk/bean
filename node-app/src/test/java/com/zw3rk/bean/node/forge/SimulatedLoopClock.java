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

import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A {@link LoopClock} whose time only moves when the producer loop sleeps, spins or "works": a
 * sleep of {@code n} ms advances {@code n} ms plus an optional {@link Overshoot} (a late OS wake),
 * each spin step advances 20 microseconds, and {@link #advance} models the duration of the produce
 * pass. Everything runs on the loop thread (the pre-build runs on a same-thread executor), so there
 * are no real-time waits.
 */
final class SimulatedLoopClock implements LoopClock {

  /** Extra nanoseconds a sleep of {@code millis} requested at {@code start} oversleeps by. */
  @FunctionalInterface
  interface Overshoot {
    long nanos(Instant start, long millis);
  }

  private static final long SPIN_STEP_NANOS = 20_000L;

  private final Instant base;
  private final AtomicLong offsetNanos = new AtomicLong();
  private final Overshoot overshoot;

  SimulatedLoopClock(Instant start, Overshoot overshoot) {
    this.base = start;
    this.overshoot = overshoot;
  }

  @Override
  public Instant now() {
    return base.plusNanos(offsetNanos.get());
  }

  @Override
  public long nanoTime() {
    return offsetNanos.get();
  }

  @Override
  public void sleepMillis(long millis) {
    long extra = overshoot.nanos(now(), millis);
    offsetNanos.addAndGet(millis * 1_000_000L + extra);
  }

  @Override
  public void onSpinWait() {
    offsetNanos.addAndGet(SPIN_STEP_NANOS);
  }

  /** Model {@code millis} of work on the loop thread (the produce pass). */
  void advance(long millis) {
    offsetNanos.addAndGet(millis * 1_000_000L);
  }
}
