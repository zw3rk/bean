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
package com.zw3rk.bean.node.perf;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.node.perf.jfr.BlockEvents;
import java.lang.management.ManagementFactory;
import java.util.HexFormat;
import jdk.jfr.Recording;
import org.junit.jupiter.api.Test;

/**
 * The no-recording overhead invariant (lode/plan/live-performance-framework.md §9 / §8 E12): when no
 * recording enables a bean event, emitting it allocates far less than when a recording is active —
 * the {@code shouldCommit()} guard skips the field writes, the hex-string build and the commit. This
 * is the allocation-probe counterpart to {@link JfrEventsTest}'s {@code shouldCommit()} assertion,
 * and what makes the events safe to leave on the hot path in production.
 */
final class JfrOverheadTest {

  @Test
  void emittingAllocatesFarLessWhenNoRecordingIsActive() {
    com.sun.management.ThreadMXBean tb =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    assumeTrue(tb.isThreadAllocatedMemorySupported());
    tb.setThreadAllocatedMemoryEnabled(true);

    byte[] hash = new byte[32];
    // The exact emit pattern the live path uses: construct, guard on shouldCommit, then build the
    // hex string + set fields + commit only when a recording wants the event.
    Runnable emit =
        () -> {
          BlockEvents.Adopted e = new BlockEvents.Adopted();
          if (e.shouldCommit()) {
            e.blockHash = HexFormat.of().formatHex(hash);
            e.slot = 1;
            e.blockNo = 1;
            e.commit();
          }
        };

    int iterations = 200_000;
    for (int i = 0; i < 20_000; i++) {
      emit.run(); // warm up the JIT so escape analysis can elide the off-path event object
    }

    long offStart = tb.getCurrentThreadAllocatedBytes();
    for (int i = 0; i < iterations; i++) {
      emit.run();
    }
    long off = tb.getCurrentThreadAllocatedBytes() - offStart;

    long on;
    try (Recording r = new Recording()) {
      r.enable("bean.block.Adopted");
      r.start();
      long onStart = tb.getCurrentThreadAllocatedBytes();
      for (int i = 0; i < iterations; i++) {
        emit.run();
      }
      on = tb.getCurrentThreadAllocatedBytes() - onStart;
      r.stop();
    }

    // The recording path allocates a per-event hex string (~160B) + commit that the no-recording
    // guard skips. Assert that per-event delta (on - off) is substantial — robust whether or not
    // escape analysis elided the off-path event object, unlike a bare off < on/2 ratio. Conservative
    // floor of 16 bytes/emit (the real delta is ~10x that).
    assertTrue(
        on - off >= (long) iterations * 16,
        "guard should save per-event allocation: off=" + off + "B on=" + on + "B over " + iterations
            + " emits");
  }
}
