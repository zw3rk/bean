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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** AD63: the maintenance budget bounds the whole run, not only the appender loop. */
final class MithrilEntityRuntimeMaintenanceBudgetAd63Test {

  private static SettledRangeAppender.Result result(SettledRangeAppender.State state) {
    return new SettledRangeAppender.Result(0, 0, state, Optional.empty());
  }

  /** (-) and regression AD63: a budget spent by the appender skips the extender tick. */
  @Test
  void ad63ExtenderIsSkippedOnceTheBudgetIsSpent() throws IOException {
    AtomicLong clock = new AtomicLong();
    AtomicInteger extender = new AtomicInteger();
    MithrilEntityRuntime.runBounded(
        () -> {
          clock.addAndGet(5_000L); // each appender tick burns the whole budget
          return result(SettledRangeAppender.State.MORE_PENDING);
        },
        () -> extender.incrementAndGet(),
        clock::get,
        1_000L,
        () -> {});
    assertEquals(0, extender.get());
  }

  /** (+) within budget the extender still ticks, with or without an appender. */
  @Test
  void ad63ExtenderTicksWithinBudget() throws IOException {
    AtomicLong clock = new AtomicLong();
    AtomicInteger extender = new AtomicInteger();
    MithrilEntityRuntime.runBounded(
        () -> result(SettledRangeAppender.State.CAUGHT_UP),
        () -> extender.incrementAndGet(),
        clock::get,
        1_000L,
        () -> {});
    MithrilEntityRuntime.runBounded(null, () -> extender.incrementAndGet(), clock::get, 1_000L, () -> {});
    assertEquals(2, extender.get());
  }

  /** (+) a BLOCKED appender is counted. */
  @Test
  void ad63BlockedIsCounted() throws IOException {
    AtomicInteger blocked = new AtomicInteger();
    MithrilEntityRuntime.runBounded(
        () -> result(SettledRangeAppender.State.BLOCKED), null, () -> 0L, 1_000L, blocked::incrementAndGet);
    assertEquals(1, blocked.get());
  }
}
