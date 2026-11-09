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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * ZD118: {@link GovernanceTracker#foldAtTick} promises its tick runs exactly once. The tracker took
 * the armed tick off the field before decoding the block, so a fold that threw at the decode
 * silently dropped it (the boundary RATIFY/ENACT tick never happened).
 */
final class Regression_zd118_armed_tick_survives_a_decode_failure {

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    hash[0] = (byte) slot;
    return new LedgerPoint(slot, hash);
  }

  /** (−) A block that cannot be decoded: the fold throws, and the tick still runs once. */
  @Test
  void anUndecodableBlockStillRunsTheArmedTickExactlyOnce() {
    GovernanceTracker t = new GovernanceTracker();
    AtomicInteger ticks = new AtomicInteger();

    assertThrows(
        RuntimeException.class,
        () ->
            t.foldAtTick(
                ticks::incrementAndGet, () -> t.applyBlock(point(20), new byte[] {(byte) 0xff})));

    assertEquals(1, ticks.get(), "the armed tick must run exactly once despite the decode failure");
  }

  /** (+) Control: the tick is not run twice when the fold never reaches the tracker either. */
  @Test
  void aFoldThatNeverReachesTheTrackerRunsTheTickOnce() {
    GovernanceTracker t = new GovernanceTracker();
    AtomicInteger ticks = new AtomicInteger();

    t.foldAtTick(ticks::incrementAndGet, () -> {});

    assertEquals(1, ticks.get());
  }
}
