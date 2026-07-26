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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.perf.LiveMetrics.Snapshot;
import com.zw3rk.bean.node.perf.jfr.BlockEvents;
import com.zw3rk.bean.observability.jfr.BeanEventNames;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;

/** Unit tests for the live-metrics aggregator (live-perf framework §8 C7). */
final class LiveMetricsTest {

  private static final double EPS = 1.0;

  @Test
  void rollingLatenciesFromExactTimestamps() {
    LiveMetrics m = new LiveMetrics(1024);
    Instant t = Instant.ofEpochSecond(1000);
    // block a: noticed→fetched 5ms, noticed→adopted 20ms.
    m.onNoticed("a", t);
    m.onFetched("a", t.plusMillis(5));
    m.onAdopted("a", t.plusMillis(20), 100);
    // block b: noticed→adopted 40ms (no fetched mark).
    m.onNoticed("b", t);
    m.onAdopted("b", t.plusMillis(40), 101);

    Snapshot s = m.snapshot();
    assertEquals(2, s.noticedCount());
    assertEquals(2, s.adoptedCount());
    assertEquals(101, s.lastAdoptedSlot());
    // noticed→adopted = {20ms, 40ms} → median 30ms.
    assertEquals(2, s.noticedToAdoptedNs().count());
    assertEquals(30_000_000.0, s.noticedToAdoptedNs().p50(), EPS);
    // fetched→adopted only for "a" = 15ms.
    assertEquals(1, s.fetchedToAdoptedNs().count());
    assertEquals(15_000_000.0, s.fetchedToAdoptedNs().p50(), EPS);
    assertTrue(s.heapUsedBytes() > 0);
  }

  @Test
  void windowEvictsOldestSamples() {
    LiveMetrics m = new LiveMetrics(2); // keep only the last 2 latencies
    Instant t = Instant.ofEpochSecond(1000);
    for (int i = 0; i < 5; i++) {
      String h = "h" + i;
      m.onNoticed(h, t);
      m.onAdopted(h, t.plusMillis(10L * (i + 1)), i);
    }
    Snapshot s = m.snapshot();
    assertEquals(5, s.adoptedCount(), "total count is cumulative");
    assertEquals(2, s.noticedToAdoptedNs().count(), "latency window is bounded");
  }

  @Test
  void acceptDispatchesRecordedEvents() throws Exception {
    Path jfr = Files.createTempFile("bean-live", ".jfr");
    List<RecordedEvent> evs;
    try (Recording r = new Recording()) {
      r.enable(BeanEventNames.BLOCK_NOTICED);
      r.enable(BeanEventNames.BLOCK_ADOPTED);
      r.start();
      BlockEvents.Noticed n = new BlockEvents.Noticed();
      n.blockHash = "z";
      n.slot = 9;
      n.blockNo = 3;
      n.commit();
      BlockEvents.Adopted a = new BlockEvents.Adopted();
      a.blockHash = "z";
      a.slot = 9;
      a.blockNo = 3;
      a.commit();
      r.stop();
      r.dump(jfr);
      evs = RecordingFile.readAllEvents(jfr);
    } finally {
      Files.deleteIfExists(jfr);
    }

    LiveMetrics m = new LiveMetrics(64);
    evs.forEach(m::accept);
    Snapshot s = m.snapshot();
    assertEquals(1, s.adoptedCount());
    assertEquals(9, s.lastAdoptedSlot());
    assertEquals(1, s.noticedToAdoptedNs().count());
  }
}
