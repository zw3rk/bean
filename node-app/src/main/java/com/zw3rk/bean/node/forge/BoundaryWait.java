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

import java.time.Duration;
import java.time.Instant;

/**
 * The precise wake (#71): sleep to {@code spinPreBoundaryMillis} before a wall-clock instant, then
 * busy-spin the rest on {@code nanoTime}. A plain {@code Thread.sleep} overshoots by ~12 ms under
 * macOS; the spin window must exceed that overshoot, which the 15 ms default does.
 *
 * <p>Two callers share it: the forge loop's slot-boundary wait ({@link ProducerService}) and the
 * Leios vote wake ({@code node.leios}, which already depends on this package; nothing here depends
 * back). The spin occupies the calling thread for up to the spin window, so callers use it on a
 * platform thread of their own, never on a shared carrier.
 */
public final class BoundaryWait {

  /** The forge's default spin window ({@code BEAN_FORGE_SPIN_PRE_BOUNDARY_MS}). */
  public static final long DEFAULT_SPIN_PRE_BOUNDARY_MILLIS = 15;

  private BoundaryWait() {}

  /**
   * Return at {@code target} or just after it, by sleep then spin on the system clock. Returns at
   * once for a target already past.
   */
  public static void spinUntil(Instant target, long spinPreBoundaryMillis)
      throws InterruptedException {
    await(true, spinPreBoundaryMillis, target, LoopClock.SYSTEM);
  }

  /**
   * Wait for {@code target}, measured from a fresh clock read. With {@code spin}: sleep to {@code
   * spinPreBoundaryMillis} before it, then busy-spin the remainder. Without: one sleep, at least
   * 1 ms.
   */
  static void await(boolean spin, long spinPreBoundaryMillis, Instant target, LoopClock clock)
      throws InterruptedException {
    if (spin) {
      long sleepMs =
          sleepBeforeSpinMillis(
              clock.now().toEpochMilli(), target.toEpochMilli(), spinPreBoundaryMillis);
      if (sleepMs > 0) {
        clock.sleepMillis(sleepMs);
      }
      long remainingNanos = Duration.between(clock.now(), target).toNanos();
      if (remainingNanos > 0) {
        long deadline = clock.nanoTime() + remainingNanos;
        while (clock.nanoTime() < deadline) {
          clock.onSpinWait();
        }
      }
    } else {
      clock.sleepMillis(Math.max(1, Duration.between(clock.now(), target).toMillis()));
    }
  }

  /**
   * Millis to sleep before busy-spinning to {@code boundaryMillis}: until {@code
   * preBoundaryMillis} before it, clamped to {@code >= 0} (already inside the spin window, or late:
   * sleep 0 and spin, or return, at once). Pure, so the policy is unit-testable.
   */
  public static long sleepBeforeSpinMillis(
      long nowMillis, long boundaryMillis, long preBoundaryMillis) {
    return Math.max(0, boundaryMillis - preBoundaryMillis - nowMillis);
  }
}
