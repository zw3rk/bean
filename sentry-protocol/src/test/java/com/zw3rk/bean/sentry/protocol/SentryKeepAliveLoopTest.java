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
package com.zw3rk.bean.sentry.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** FAD-07: sentry keepalive failures must close their owning mux/connection. */
final class SentryKeepAliveLoopTest {

  @Test
  @Timeout(5)
  void failedInitialProbeClosesTheOwner() {
    AtomicInteger closes = new AtomicInteger();

    SentryKeepAliveLoop.run(
        0x5E0,
        true,
        1,
        () -> true,
        cookie -> {
          throw new RuntimeException("dead keepalive channel");
        },
        closes::incrementAndGet);

    assertEquals(1, closes.get(), "a failed immediate probe closes the owning mux once");
  }

  @Test
  @Timeout(5)
  void failedPeriodicProbeClosesTheOwner() {
    AtomicInteger probes = new AtomicInteger();
    AtomicInteger closes = new AtomicInteger();

    SentryKeepAliveLoop.run(
        0x5E0,
        false,
        1,
        () -> true,
        cookie -> {
          probes.incrementAndGet();
          throw new RuntimeException("dead keepalive channel");
        },
        closes::incrementAndGet);

    assertEquals(1, probes.get(), "the failing periodic probe ran once");
    assertEquals(1, closes.get(), "periodic keepalive failure closes the owning mux once");
  }

  @Test
  @Timeout(5)
  void gracefulStopDoesNotCloseTheOwner() {
    AtomicBoolean first = new AtomicBoolean(true);
    AtomicInteger probes = new AtomicInteger();
    AtomicInteger closes = new AtomicInteger();

    SentryKeepAliveLoop.run(
        0x5E0,
        false,
        1,
        () -> first.getAndSet(false),
        cookie -> probes.incrementAndGet(),
        closes::incrementAndGet);

    assertEquals(0, probes.get(), "the loop stopped before probing a closed connection");
    assertEquals(0, closes.get(), "graceful stop is not a keepalive failure");
  }
}
