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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** ZD102 / ZD215: boundary confirmation and the tip probe stop dialling once a stop is set. */
final class Regression_zd102_zd215_probes_honour_stop {

  private static List<FromGenesisSync.Peer> peers(int n) {
    return java.util.stream.IntStream.range(0, n)
        .mapToObj(i -> new FromGenesisSync.Peer("h" + i, 3001))
        .toList();
  }

  @Test
  void aMajorityConfirmsWithoutDialingTheRest() {
    AtomicInteger dials = new AtomicInteger();
    assertTrue(
        TurboResidueCatchUp.confirmMajority(
            peers(5),
            () -> false,
            p -> {
              dials.incrementAndGet();
              return true;
            }));
    assertEquals(3, dials.get());
  }

  @Test
  void aStopNeverConfirmsAndDialsNoFurtherPeer() {
    AtomicInteger dials = new AtomicInteger();
    assertFalse(
        TurboResidueCatchUp.confirmMajority(
            peers(5),
            () -> dials.get() >= 1, // stop after the first dial
            p -> {
              dials.incrementAndGet();
              return true;
            }));
    assertEquals(1, dials.get());
  }

  @Test
  void theTipProbeDialsNoPeerOnceStopped() {
    AtomicInteger polls = new AtomicInteger();
    ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    try {
      // Each dial of an unresolvable name would cost a connect attempt; a set stop skips them all.
      assertTrue(
          TurboResidueCatchUp.probeTipsByPeer(
                  peers(50), 1L, 15_000L, pool, () -> polls.incrementAndGet() > 0)
              .isEmpty());
      assertEquals(1, polls.get(), "stopped at the first peer, no further polling or dialing");
    } finally {
      pool.shutdownNow();
    }
  }
}
