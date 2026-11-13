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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;
import org.junit.jupiter.api.Test;

/**
 * E15 (e): the pending wait's build reserve is fed by the forge loop's build time of cache-miss
 * builds only. A pre-build hit takes only the sign and append part and would pull the reserve down
 * to its floor just before a miss needs the real figure.
 */
final class Regression_e15_build_reserve_is_fed_by_misses {

  @Test
  void aPrebuildHitLeavesTheReserveAloneAndAMissUpdatesIt() {
    AtomicLong reserve = new AtomicLong();
    AtomicReference<String> status = new AtomicReference<>("miss(none)");
    LongConsumer sink = ProducerWiring.buildReserveSink(reserve, status::get);

    sink.accept(300_000_000L); // a cache-miss build: 300 ms
    assertEquals(300_000_000L, reserve.get());

    status.set("hit");
    sink.accept(12_000_000L); // a hit: 12 ms of sign and append
    assertEquals(300_000_000L, reserve.get(), "a hit does not shrink the reserve");

    status.set("miss(tip)");
    sink.accept(250_000_000L);
    assertEquals(250_000_000L, reserve.get());

    status.set("off"); // no pre-build configured: every build is a full build
    sink.accept(200_000_000L);
    assertEquals(200_000_000L, reserve.get());
  }

  @Test
  void aNullStatusCountsAsAFullBuild() {
    AtomicLong reserve = new AtomicLong();
    ProducerWiring.buildReserveSink(reserve, () -> null).accept(77L);
    assertEquals(77L, reserve.get());
  }
}
