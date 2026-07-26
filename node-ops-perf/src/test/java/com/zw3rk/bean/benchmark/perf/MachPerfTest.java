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

import com.zw3rk.bean.observability.jfr.BeanEventNames;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;

/** Unit test for {@code bean-perf machperf} (live-perf framework §8 B5). */
final class MachPerfTest {

  private static final double EPS = 1.0;

  @Test
  void reducesPerStageCdfsFromStageEvents() throws Exception {
    Path jfr = Files.createTempFile("bean-machperf", ".jfr");
    List<RecordedEvent> evs;
    try (Recording r = new Recording()) {
      r.enable(BeanEventNames.STAGE);
      r.start();
      stage("DECODE", 100);
      stage("DECODE", 200);
      stage("DECODE", 300);
      stage("WITNESS_VERIFY", 5000);
      r.stop();
      r.dump(jfr);
      evs = RecordingFile.readAllEvents(jfr);
    } finally {
      Files.deleteIfExists(jfr);
    }

    MachPerf.Report rep = MachPerf.reduce(evs);
    assertEquals(3, rep.stageNs().get("DECODE").count());
    assertEquals(200.0, rep.stageNs().get("DECODE").p50(), EPS); // median of 100,200,300
    assertEquals(300.0, rep.stageNs().get("DECODE").max(), EPS);
    assertEquals(1, rep.stageNs().get("WITNESS_VERIFY").count());
    assertEquals(5000.0, rep.stageNs().get("WITNESS_VERIFY").p50(), EPS);
    // No GC / pinning events were enabled in this recording.
    assertEquals(0, rep.gcPauses());
    assertEquals(0, rep.pinnedCount());
  }

  private static void stage(String name, long nanos) {
    PerfTestEvents.Stage event = new PerfTestEvents.Stage();
    event.stage = name;
    event.nanos = nanos;
    event.commit();
  }
}
