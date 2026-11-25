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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.sync.SyncUnitTimers.Cause;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The peer sync's default-off unit timers: the wait causes and the rows they write. */
final class SyncUnitTimersTest {

  @Test
  void theWaitCauseFollowsThePipelineState() {
    assertEquals(Cause.HEADER, SyncUnitTimers.causeOf(false, false, 5));
    assertEquals(Cause.QUEUED, SyncUnitTimers.causeOf(true, false, 5));
    assertEquals(Cause.HOL, SyncUnitTimers.causeOf(true, true, 5));
    assertEquals(Cause.FETCH, SyncUnitTimers.causeOf(true, true, 0));
  }

  @Test
  void offByDefaultDoesNothing() {
    SyncUnitTimers off = new SyncUnitTimers(null);
    assertFalse(off.enabled());
    off.fetchStart(1, "p:1");
    assertFalse(off.fetching(1));
  }

  @Test
  void writesOneRowPerFetchAndPerLongWait(@TempDir Path dir) throws IOException {
    Path file = dir.resolve("units.tsv");
    SyncUnitTimers t = new SyncUnitTimers(file);
    t.fetchStart(7, "a:1");
    assertTrue(t.fetching(7));
    t.fetchEnd(7, "a:1", 2_500_000_000L, 1000, 12_345, "deadline");
    assertFalse(t.fetching(7));
    t.fetchStart(7, "b:2");
    long[] wait = new long[Cause.values().length];
    wait[Cause.HOL.ordinal()] = 3_000_000_000L;
    t.waitEnded(7, 1, wait, 4, true);
    long[] shortWait = new long[Cause.values().length];
    shortWait[Cause.FETCH.ordinal()] = 10_000_000L;
    t.waitEnded(8, 0, shortWait, 0, false); // under a second: no row
    t.fetchEnd(7, "b:2", 900_000_000L, 1000, 12_345, "ok");

    List<String> rows = Files.readAllLines(file);
    assertEquals(3, rows.size());
    String[] f1 = rows.get(0).split("\t");
    assertEquals("F", f1[0]);
    assertEquals("7", f1[2]);
    assertEquals("a:1", f1[3]);
    assertEquals("2500", f1[4]);
    assertEquals("deadline", f1[7]);
    assertEquals("1", f1[8]);
    String[] s = rows.get(1).split("\t");
    assertEquals("S", s[0]);
    assertEquals("3000", s[3]);
    assertEquals("3000", s[4]);
    assertEquals("b:2", s[8]);
    assertEquals("2", s[10], "the second attempt holds the head");
    assertEquals("4", s[11]);
    assertEquals("1", s[12], "the overdue hedge was on");
    assertEquals("ok", rows.get(2).split("\t")[7]);
  }
}
