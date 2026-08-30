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
import static org.junit.jupiter.api.Assertions.assertFalse;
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

  /**
   * A5 of the de-static plan: the pure filter decision behind {@link LiveMetrics#accept}, before
   * any JFR plumbing. {@code -1} is the sentinel for "accept every network" (today's single-network
   * behaviour, the 1-arg constructor's default); a missing {@code networkMagic} field is fail-open
   * (accepted regardless of the requested filter) so a recording predating this feature, or an
   * event family this feature never covers, is never silently dropped.
   */
  @Test
  void filterPredicateTruthTable() {
    // filter -1 accepts every event, whatever its magic (or its presence).
    assertTrue(LiveMetrics.accepts(-1L, true, 2L));
    assertTrue(LiveMetrics.accepts(-1L, true, 764824073L));
    assertTrue(LiveMetrics.accepts(-1L, false, 999L));
    // filter 2 (preview) accepts only an event actually carrying magic 2.
    assertTrue(LiveMetrics.accepts(2L, true, 2L));
    assertFalse(LiveMetrics.accepts(2L, true, 764824073L));
    // A missing field accepts regardless of the (irrelevant, since absent) event magic value.
    assertTrue(LiveMetrics.accepts(2L, false, 999L));
    assertTrue(LiveMetrics.accepts(2L, false, 2L));
  }

  @Test
  void acceptSkipsEventsFromADifferentNetworkWhenFiltered() throws Exception {
    Path jfr = Files.createTempFile("bean-live-magic", ".jfr");
    List<RecordedEvent> evs;
    try (Recording r = new Recording()) {
      r.enable(BeanEventNames.BLOCK_NOTICED);
      r.start();
      BlockEvents.Noticed mainnet = new BlockEvents.Noticed();
      mainnet.blockHash = "other-network";
      mainnet.slot = 1;
      mainnet.blockNo = 1;
      mainnet.networkMagic = 764824073L;
      mainnet.commit();
      BlockEvents.Noticed preview = new BlockEvents.Noticed();
      preview.blockHash = "my-network";
      preview.slot = 2;
      preview.blockNo = 2;
      preview.networkMagic = 2L;
      preview.commit();
      r.stop();
      r.dump(jfr);
      evs = RecordingFile.readAllEvents(jfr);
    } finally {
      Files.deleteIfExists(jfr);
    }

    LiveMetrics filtered = new LiveMetrics(64, 2L);
    evs.forEach(filtered::accept);
    assertEquals(
        1, filtered.snapshot().noticedCount(), "only the magic=2 event should have been counted");
  }

  @Test
  void oneArgConstructorAcceptsEveryNetwork() throws Exception {
    // The 1-arg constructor must stay byte-identical to today: -1 (accept all), not the filtered
    // default a naive "0 unless configured" choice would have picked.
    Path jfr = Files.createTempFile("bean-live-nomagic", ".jfr");
    List<RecordedEvent> evs;
    try (Recording r = new Recording()) {
      r.enable(BeanEventNames.BLOCK_NOTICED);
      r.start();
      BlockEvents.Noticed ev = new BlockEvents.Noticed();
      ev.blockHash = "x";
      ev.slot = 1;
      ev.blockNo = 1;
      ev.networkMagic = 764824073L;
      ev.commit();
      r.stop();
      r.dump(jfr);
      evs = RecordingFile.readAllEvents(jfr);
    } finally {
      Files.deleteIfExists(jfr);
    }

    LiveMetrics m = new LiveMetrics(64);
    evs.forEach(m::accept);
    assertEquals(1, m.snapshot().noticedCount());
  }
}
