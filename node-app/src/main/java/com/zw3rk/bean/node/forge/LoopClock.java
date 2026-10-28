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

/**
 * The producer loop's time source and waits: the clock reads behind its slot and boundary decisions
 * and the sleeps/spins that carry it to the next boundary. {@link #SYSTEM} is the production
 * implementation (plain {@code Instant.now}, {@code System.nanoTime}, {@code Thread.sleep}, {@code
 * Thread.onSpinWait}); tests inject a simulated clock to drive whole loop iterations.
 */
interface LoopClock {

  /** Wall-clock now (what the slot is derived from). */
  Instant now();

  /** Monotonic nanoseconds, for the busy-spin deadline. */
  long nanoTime();

  /** Sleep for {@code millis}. */
  void sleepMillis(long millis) throws InterruptedException;

  /** One busy-spin step. */
  void onSpinWait();

  LoopClock SYSTEM =
      new LoopClock() {
        @Override
        public Instant now() {
          return Instant.now();
        }

        @Override
        public long nanoTime() {
          return System.nanoTime();
        }

        @Override
        public void sleepMillis(long millis) throws InterruptedException {
          Thread.sleep(millis);
        }

        @Override
        public void onSpinWait() {
          Thread.onSpinWait();
        }
      };
}
