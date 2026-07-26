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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.node.bench.StageTimer.Stage;
import com.zw3rk.bean.node.perf.jfr.BlockEvents;
import com.zw3rk.bean.node.perf.jfr.StageEvent;
import com.zw3rk.bean.observability.jfr.BeanEventNames;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;

/**
 * Proves the JFR substrate end-to-end (lode/plan/live-performance-framework.md §8 A2): the bean.*
 * events and {@link JfrStageTimer} commit into a recording with the right fields, and emit nothing
 * (and allocate no event payload) when no recording is active.
 */
final class JfrEventsTest {

  /** Run {@code body} with a recording enabling {@code names}; return the recorded events. */
  private static List<RecordedEvent> record(Runnable body, String... names) throws Exception {
    Path jfr = Files.createTempFile("bean-perf-test", ".jfr");
    try (Recording r = new Recording()) {
      for (String n : names) {
        r.enable(n);
      }
      r.start();
      body.run();
      r.stop();
      r.dump(jfr);
      return RecordingFile.readAllEvents(jfr);
    } finally {
      Files.deleteIfExists(jfr);
    }
  }

  @Test
  void stageTimerCommitsStageEvents() throws Exception {
    List<RecordedEvent> evs =
        record(
            () -> {
              JfrStageTimer t = new JfrStageTimer();
              t.record(Stage.DECODE, 1234);
              t.record(Stage.WITNESS_VERIFY, 9000);
            },
            BeanEventNames.STAGE);

    List<RecordedEvent> stages =
        evs.stream().filter(e -> e.getEventType().getName().equals(BeanEventNames.STAGE)).toList();
    assertEquals(2, stages.size());
    RecordedEvent decode =
        stages.stream()
            .filter(e -> e.getString("stage").equals("DECODE"))
            .findFirst()
            .orElseThrow();
    assertEquals(1234, decode.getDuration("nanos").toNanos());
    RecordedEvent witness =
        stages.stream()
            .filter(e -> e.getString("stage").equals("WITNESS_VERIFY"))
            .findFirst()
            .orElseThrow();
    assertEquals(9000, witness.getDuration("nanos").toNanos());
  }

  @Test
  void blockAdoptedEventCarriesItsFields() throws Exception {
    List<RecordedEvent> evs =
        record(
            () -> {
              BlockEvents.Adopted a = new BlockEvents.Adopted();
              a.blockHash = "deadbeef";
              a.slot = 100;
              a.blockNo = 7;
              a.tipDeltaSlots = 2;
              a.commit();
            },
            BeanEventNames.BLOCK_ADOPTED);

    RecordedEvent adopted =
        evs.stream()
            .filter(e -> e.getEventType().getName().equals(BeanEventNames.BLOCK_ADOPTED))
            .findFirst()
            .orElseThrow();
    assertEquals("deadbeef", adopted.getString("blockHash"));
    assertEquals(100, adopted.getLong("slot"));
    assertEquals(7, adopted.getLong("blockNo"));
    assertEquals(2, adopted.getLong("tipDeltaSlots"));
  }

  @Test
  void noRecordingMeansNoCommitAndNoWork() {
    // With no recording enabling them, shouldCommit() is the cheap volatile read → false,
    // so the live path takes the no-op branch and writes no fields (the §9 invariant).
    assertFalse(new StageEvent().shouldCommit());
    assertFalse(new BlockEvents.Adopted().shouldCommit());
    assertFalse(new BlockEvents.Noticed().shouldCommit());
    assertDoesNotThrow(() -> new JfrStageTimer().record(Stage.APPLY, 99));
  }
}
