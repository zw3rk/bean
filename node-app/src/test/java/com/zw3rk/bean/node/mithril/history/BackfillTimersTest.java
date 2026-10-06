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
package com.zw3rk.bean.node.mithril.history;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The backfill phase timers: inert by default, marginal (not cumulative) progress rates. */
final class BackfillTimersTest {

  @Test
  void offByDefaultAndSilent() {
    BackfillTimers t = BackfillTimers.disabled();
    assertFalse(t.isEnabled());
    t.add(BackfillTimers.Phase.DECODE, 5);
    assertEquals(0, t.nanos(BackfillTimers.Phase.DECODE));
    assertEquals("", t.summary());
    List<String> lines = new ArrayList<>();
    t.progress(lines::add, 0, 1, 1, 1, 1);
    t.progress(lines::add, 0, 2, 2, 1, 1);
    assertTrue(lines.isEmpty());
    ImmutableChunkSource src = c -> null;
    assertSame(src, t.timed(src));
  }

  @Test
  void enabledChargesPhasesAndTimedSourceChargesDownload() throws Exception {
    BackfillTimers t = BackfillTimers.enabled();
    t.add(BackfillTimers.Phase.DECODE, 7);
    t.add(BackfillTimers.Phase.DECODE, 3);
    assertEquals(10, t.nanos(BackfillTimers.Phase.DECODE));
    ImmutableChunkSource slow =
        c -> {
          try {
            Thread.sleep(5);
          } catch (InterruptedException e) {
            throw new java.io.IOException(e);
          }
          return new ImmutableFileReconstructor.Trio(new byte[1], new byte[1], new byte[1]);
        };
    t.timed(slow).fetch(0);
    assertTrue(t.nanos(BackfillTimers.Phase.DOWNLOAD_UNPACK) >= 5_000_000L);
    assertTrue(t.summary().contains("download + unpack"));
  }

  @Test
  void progressLineReportsTheMarginalRateBetweenSamples() throws Exception {
    BackfillTimers t = BackfillTimers.enabled();
    List<String> lines = new ArrayList<>();
    t.progress(lines::add, 0, 10, 10, 100, 1000); // first call only takes the sample
    assertTrue(lines.isEmpty());
    Thread.sleep(50);
    t.progress(lines::add, 0, 20, 20, 200, 2000); // 10 chunks in ~0.05 s
    assertEquals(1, lines.size());
    assertTrue(lines.get(0).contains("chunk=20"), lines.get(0));
    // Marginal: 10 chunks over the interval, i.e. well above 1 chunk/s; a cumulative rate over the
    // whole run would be 20 chunks over the same ~0.05 s and print a different number.
    double rate =
        Double.parseDouble(lines.get(0).replaceAll(".*marginal=([0-9.]+) chunks/s.*", "$1"));
    assertTrue(rate > 10 && rate < 250, "rate " + rate);
  }
}
