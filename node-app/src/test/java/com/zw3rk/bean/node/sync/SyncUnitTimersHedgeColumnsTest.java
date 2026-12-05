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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The hedge A/B columns of the unit timers: every H row names its unit's era, epoch, block count
 * and completed bytes, and every unit gets one U row so all row types join by seq.
 */
final class SyncUnitTimersHedgeColumnsTest {

  @Test
  void eraArmsMapToEraNames() {
    assertEquals("Byron", SyncUnitTimers.eraName(0));
    assertEquals("Byron", SyncUnitTimers.eraName(1));
    assertEquals("Shelley", SyncUnitTimers.eraName(2));
    assertEquals("Allegra", SyncUnitTimers.eraName(3));
    assertEquals("Mary", SyncUnitTimers.eraName(4));
    assertEquals("Alonzo", SyncUnitTimers.eraName(5));
    assertEquals("Babbage", SyncUnitTimers.eraName(6));
    assertEquals("Conway", SyncUnitTimers.eraName(7));
    assertEquals("arm9", SyncUnitTimers.eraName(9));
  }

  @Test
  void hedgeRowsCarryEraEpochBlocksAndBytes(@TempDir Path dir) throws IOException {
    Path file = dir.resolve("units.tsv");
    SyncUnitTimers t = new SyncUnitTimers(file);
    t.unitDefined(11, "Babbage", 400, 1000, 90_000_000L);
    t.fetchStart(11, "a:1");
    // The overdue hedge fires while the first attempt is still running: no completed bytes yet.
    t.hedged(11, 1, 4_000_000_000L);

    List<String> rows = Files.readAllLines(file);
    assertEquals(2, rows.size());
    String[] u = rows.get(0).split("\t");
    assertEquals("U", u[0]);
    assertEquals("11", u[2]);
    assertEquals("Babbage", u[3]);
    assertEquals("400", u[4]);
    assertEquals("1000", u[5]);
    assertEquals("90000000", u[6]);
    String[] h = rows.get(1).split("\t");
    assertEquals("H", h[0]);
    assertEquals("11", h[2]);
    assertEquals("1", h[3]);
    assertEquals("a:1", h[6]);
    assertEquals("Babbage", h[7]);
    assertEquals("400", h[8]);
    assertEquals("1000", h[9]);
    assertEquals("-1", h[10], "no attempt finished before the hedge fired");
  }

  @Test
  void hedgeRowsSeeAnEarlierCompletedFetch(@TempDir Path dir) throws IOException {
    Path file = dir.resolve("units.tsv");
    SyncUnitTimers t = new SyncUnitTimers(file);
    t.unitDefined(12, "Alonzo", 300, 1000, 60_000_000L);
    t.fetchStart(12, "a:1");
    t.fetchEnd(12, "a:1", 1_000_000_000L, 1000, 460_000, "ok");
    // A later re-fetch of the same unit stalls and is hedged: the earlier bytes show.
    t.fetchStart(12, "b:2");
    t.hedged(12, 1, 4_000_000_000L);

    List<String> rows = Files.readAllLines(file);
    assertEquals(3, rows.size());
    String[] h = rows.get(2).split("\t");
    assertEquals("H", h[0]);
    assertEquals("Alonzo", h[7]);
    assertEquals("300", h[8]);
    assertEquals("1000", h[9]);
    assertEquals("460000", h[10]);
  }

  @Test
  void hedgeRowsWithoutMetadataStayReadable(@TempDir Path dir) throws IOException {
    Path file = dir.resolve("units.tsv");
    SyncUnitTimers t = new SyncUnitTimers(file);
    t.fetchStart(13, "a:1");
    t.hedged(13, 2, 4_000_000_000L);

    List<String> rows = Files.readAllLines(file);
    assertEquals(1, rows.size());
    String[] h = rows.get(0).split("\t");
    assertEquals("H", h[0]);
    assertEquals("2", h[3]);
    assertEquals("-", h[7]);
    assertEquals("-1", h[8]);
    assertEquals("-1", h[9]);
    assertEquals("-1", h[10]);
  }

  @Test
  void drainEvictsEveryDrainedFollower(@TempDir Path dir) throws IOException {
    Path file = dir.resolve("units.tsv");
    SyncUnitTimers t = new SyncUnitTimers(file);
    for (long seq = 20; seq < 24; seq++) {
      t.unitDefined(seq, "Babbage", 400, 1000, 90_000_000L);
      t.fetchStart(seq, "a:1");
      t.fetchEnd(seq, "a:1", 1_000_000_000L, 1000, 460_000, "ok");
    }
    // The store drains head 20 plus followers 21-23 in one episode; the wait is short, so no
    // S row, but every drained unit must leave the maps.
    t.waitEnded(20, 4, new long[SyncUnitTimers.Cause.values().length], 0, false);
    for (long seq = 20; seq < 24; seq++) {
      t.fetchStart(seq, "b:2");
      t.hedged(seq, 1, 4_000_000_000L);
    }
    List<String> rows = Files.readAllLines(file);
    // 4 U + 4 F + 4 H rows, no S row.
    assertEquals(12, rows.size());
    for (int i = 8; i < 12; i++) {
      String[] h = rows.get(i).split("\t");
      assertEquals("H", h[0]);
      assertEquals("-", h[7], "drained unit " + h[2] + " keeps no era");
      assertEquals("-1", h[10], "drained unit " + h[2] + " keeps no bytes");
    }
  }

  @Test
  void staleLoserFetchEndDoesNotReAddBytes(@TempDir Path dir) throws IOException {
    Path file = dir.resolve("units.tsv");
    SyncUnitTimers t = new SyncUnitTimers(file);
    t.unitDefined(30, "Babbage", 400, 1000, 90_000_000L);
    t.fetchStart(30, "a:1");
    t.fetchEnd(30, "a:1", 2_000_000_000L, 1000, 460_000, "ok");
    t.waitEnded(30, 1, new long[SyncUnitTimers.Cause.values().length], 0, false);
    // A stale hedge duplicate finishes after the drain: its bytes must not come back.
    t.fetchEnd(30, "b:2", 9_000_000_000L, 1000, 470_000, "ok");
    t.fetchStart(30, "c:3");
    t.hedged(30, 2, 4_000_000_000L);
    List<String> rows = Files.readAllLines(file);
    String[] h = rows.get(rows.size() - 1).split("\t");
    assertEquals("H", h[0]);
    assertEquals("-1", h[10], "evicted unit keeps no bytes from the stale loser");
  }
}
