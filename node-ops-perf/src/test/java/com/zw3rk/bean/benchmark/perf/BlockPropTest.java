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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.benchmark.perf.BlockProp.BlockTimeline;
import com.zw3rk.bean.benchmark.perf.BlockProp.Report;
import com.zw3rk.bean.observability.jfr.BeanEventNames;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;

/** Unit tests for the {@code bean-perf blockprop} analyser (live-perf framework §8 B4). */
final class BlockPropTest {

  private static final double EPS = 1.0; // nanoseconds; exact integer ms inputs

  private static BlockTimeline tl(
      String hash, long slot, long noticedMs, long fetchedMs, long adoptedMs) {
    Instant base = Instant.ofEpochSecond(1_000_000);
    return new BlockTimeline(
        hash,
        slot,
        1,
        base.plusMillis(noticedMs),
        null,
        base.plusMillis(fetchedMs),
        null,
        base.plusMillis(adoptedMs),
        null);
  }

  @Test
  void reduceComputesTransitionCdfs() {
    // 3 blocks: noticed→fetched = {10,20,30}ms, fetched→adopted = {15,30,45}ms, n→a = {25,50,75}ms.
    Report r =
        BlockProp.reduce(
            List.of(tl("a", 1, 0, 10, 25), tl("b", 2, 0, 20, 50), tl("c", 3, 0, 30, 75)));

    assertEquals(3, r.blocks());
    assertEquals(3, r.distinctSlots());
    assertEquals(0, r.slotBattles());
    assertEquals(3, r.noticedToFetchedNs().count());
    assertEquals(20_000_000.0, r.noticedToFetchedNs().p50(), EPS); // median 20ms
    assertEquals(30_000_000.0, r.fetchedToAdoptedNs().p50(), EPS); // median 30ms
    assertEquals(50_000_000.0, r.noticedToAdoptedNs().p50(), EPS); // median 50ms
    assertEquals(0, r.requestedToFetchedNs().count()); // no Requested marks here
  }

  @Test
  void slotBattlesCountSlotsWithMoreThanOneAdoptedBlock() {
    Report r =
        BlockProp.reduce(
            List.of(
                tl("a", 7, 0, 10, 20), // two adopted blocks at slot 7 → one battle
                tl("b", 7, 0, 10, 20),
                tl("c", 8, 0, 10, 20)));
    assertEquals(1, r.slotBattles());
    assertEquals(2, r.distinctSlots());
  }

  @Test
  void ingestJoinsEventsByBlockHash() throws Exception {
    Path jfr = Files.createTempFile("bean-blockprop", ".jfr");
    List<RecordedEvent> evs;
    try (Recording r = new Recording()) {
      r.enable(BeanEventNames.BLOCK_NOTICED);
      r.enable(BeanEventNames.BLOCK_FETCHED);
      r.enable(BeanEventNames.BLOCK_ADOPTED);
      r.start();
      PerfTestEvents.Noticed n = new PerfTestEvents.Noticed();
      n.blockHash = "aa";
      n.slot = 5;
      n.blockNo = 2;
      n.headerBytes = 600;
      n.commit();
      PerfTestEvents.Fetched f = new PerfTestEvents.Fetched();
      f.blockHash = "aa";
      f.slot = 5;
      f.blockBytes = 1024;
      f.commit();
      PerfTestEvents.Adopted a = new PerfTestEvents.Adopted();
      a.blockHash = "aa";
      a.slot = 5;
      a.blockNo = 2;
      a.commit();
      r.stop();
      r.dump(jfr);
      evs = RecordingFile.readAllEvents(jfr);
    } finally {
      Files.deleteIfExists(jfr);
    }

    Map<String, BlockTimeline> timelines = BlockProp.ingest(evs);
    assertEquals(1, timelines.size());
    BlockTimeline t = timelines.get("aa");
    assertNotNull(t);
    assertEquals(5, t.slot());
    assertEquals(2, t.blockNo());
    assertNotNull(t.noticed());
    assertNotNull(t.fetched());
    assertNotNull(t.adopted());
    assertTrue(t.noticedToAdopted().isPresent());
    assertTrue(t.noticedToAdopted().getAsLong() >= 0);

    // And the full pipeline reduces without error.
    Report report = BlockProp.reduce(timelines.values());
    assertEquals(1, report.blocks());
  }
}

/** Test-local JFR emitters keep the Bitgongjakso performance tool independent of node-app. */
final class PerfTestEvents {

  private PerfTestEvents() {}

  @Name(BeanEventNames.BLOCK_NOTICED)
  @StackTrace(false)
  static final class Noticed extends Event {
    public String blockHash;
    public long slot;
    public long blockNo;
    public int headerBytes;
  }

  @Name(BeanEventNames.BLOCK_FETCHED)
  @StackTrace(false)
  static final class Fetched extends Event {
    public String blockHash;
    public long slot;
    public int blockBytes;
  }

  @Name(BeanEventNames.BLOCK_ADOPTED)
  @StackTrace(false)
  static final class Adopted extends Event {
    public String blockHash;
    public long slot;
    public long blockNo;
  }

  @Name(BeanEventNames.FORGE_LEADERSHIP)
  @StackTrace(false)
  static final class Leadership extends Event {
    public long slot;
    public boolean forged;
  }

  @Name(BeanEventNames.FORGE_FORGED)
  @StackTrace(false)
  static final class Forged extends Event {
    public long slot;
    public long blockNo;
    public long firstByteDelayMs;
  }

  @Name(BeanEventNames.STAGE)
  @StackTrace(false)
  static final class Stage extends Event {
    public String stage;

    @Timespan(Timespan.NANOSECONDS)
    public long nanos;
  }
}
