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
package com.zw3rk.bean.benchmark.perf;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.node.perf.jfr.ForgeEvents;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;

/** Unit test for {@code bean-perf forge} (live-perf framework §8 D9). */
final class ForgePerfTest {

  private static final double EPS = 1.0;

  @Test
  void reducesLeadershipAndForgeTimeliness() throws Exception {
    Path jfr = Files.createTempFile("bean-forge", ".jfr");
    List<RecordedEvent> evs;
    try (Recording r = new Recording()) {
      r.enable("bean.forge.Leadership");
      r.enable("bean.forge.Forged");
      r.start();
      // 3 leadership outcomes (2 led, 1 not), 2 forged blocks: one prompt (100ms), one late (2000ms).
      leadership(1, true);
      leadership(2, false);
      leadership(3, true);
      forged(1, 10, 100);
      forged(3, 11, 2000);
      r.stop();
      r.dump(jfr);
      evs = RecordingFile.readAllEvents(jfr);
    } finally {
      Files.deleteIfExists(jfr);
    }

    ForgePerf.Report rep = ForgePerf.reduce(evs);
    assertEquals(3, rep.slotsEvaluated(), "one Leadership event per slot evaluated");
    assertEquals(2, rep.forgedCount());
    assertEquals(1, rep.lateForgeCount(), "one forge was >1000ms after slot start");
    assertEquals(2, rep.firstByteDelayMs().count());
    assertEquals(1050.0, rep.firstByteDelayMs().p50(), EPS); // median of {100, 2000}
  }

  private static void leadership(long slot, boolean led) {
    ForgeEvents.Leadership e = new ForgeEvents.Leadership();
    e.slot = slot;
    e.forged = led;
    e.commit();
  }

  private static void forged(long slot, long blockNo, long delayMs) {
    ForgeEvents.Forged e = new ForgeEvents.Forged();
    e.slot = slot;
    e.blockNo = blockNo;
    e.firstByteDelayMs = delayMs;
    e.commit();
  }
}
