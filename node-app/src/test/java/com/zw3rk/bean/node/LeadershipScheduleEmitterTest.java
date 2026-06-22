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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.LeadershipScheduleEmitter.PoolLeaders;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The iCalendar format the leadership-schedule emitter writes — one VEVENT per leader slot at the
 * slot's wall-clock time, scoped to the target epoch. (The VRF/leader computation that produces the
 * slots is {@link com.zw3rk.bean.consensus.BlockForge}'s, tested there and cross-checked
 * against {@code cardano-cli} in {@code LeadershipScheduleIT}; this covers the calendar assembly.)
 */
final class LeadershipScheduleEmitterTest {

  // Preview genesis (midnight UTC) — wall-clock(slot) = start + slot·1s, as the node uses.
  private static final Instant PREVIEW_START = Instant.parse("2022-10-25T00:00:00Z");

  @Test
  void buildsOneVeventPerLeaderSlotScopedToTheEpoch() {
    List<PoolLeaders> leaders =
        List.of(
            new PoolLeaders("BEAN6", "d5854d7bc2e5cc03", List.of(115024658L, 115064724L)),
            new PoolLeaders("BEAN8", "0505176ec91c5e6a", List.of(115051677L)));

    String ics = LeadershipScheduleEmitter.buildIcal(1331, leaders, PREVIEW_START);

    assertTrue(ics.startsWith("BEGIN:VCALENDAR"), "valid iCalendar");
    assertTrue(ics.contains("X-WR-CALNAME:cardano-bean leader slots (epoch 1331)"), "epoch-scoped");
    assertEquals(3, countOccurrences(ics, "BEGIN:VEVENT"), "one VEVENT per leader slot (2+1)");
    assertTrue(ics.contains("SUMMARY:BEAN6 block (slot 115024658)"), "BEAN6's first slot");
    assertTrue(ics.contains("SUMMARY:BEAN8 block (slot 115051677)"), "BEAN8's slot");
    assertTrue(ics.contains("d5854d7bc2e5cc03"), "the pool id is in the description");
    // wall-clock of slot 115024658 = 2022-10-25T00:00:00Z + 115024658 s.
    assertTrue(
        ics.contains("DTSTART:" + utc(PREVIEW_START.plusSeconds(115024658))),
        "DTSTART is the slot's wall-clock time");
    assertTrue(ics.trim().endsWith("END:VCALENDAR"), "closed calendar");
  }

  @Test
  void emptyScheduleIsAValidEmptyCalendar() {
    String ics = LeadershipScheduleEmitter.buildIcal(1332, List.of(), PREVIEW_START);
    assertTrue(ics.contains("X-WR-CALNAME:cardano-bean leader slots (epoch 1332)"));
    assertEquals(0, countOccurrences(ics, "BEGIN:VEVENT"), "no events when no pool leads");
    assertTrue(ics.trim().endsWith("END:VCALENDAR"));
  }

  // ── #110: the next epoch's schedule may only be emitted once its η nonce has frozen ──

  @Test
  void nextEpochNonceIsStableOnlyFromTheFreezePoint() {
    long firstSlotNextEpoch = 115_516_800L; // a representative Preview epoch boundary
    long stab = 80 * 432; // Preview randomness-stabilisation window: 80·k = 34560 slots
    long freeze = firstSlotNextEpoch - stab; // 115_482_240

    // Early in the current epoch (a full epoch before the boundary) η is far from frozen.
    assertFalse(
        LeadershipScheduleEmitter.nextEpochNonceStable(
            firstSlotNextEpoch - 432_000L + 1_000L, firstSlotNextEpoch, stab),
        "early in the current epoch the next-epoch η is still evolving");
    // One slot before the freeze point a late block could still change it.
    assertFalse(
        LeadershipScheduleEmitter.nextEpochNonceStable(freeze - 1, firstSlotNextEpoch, stab),
        "one slot before the freeze point the next-epoch η is not yet final");

    // At the freeze point and beyond, η is frozen — the schedule is authoritative.
    assertTrue(
        LeadershipScheduleEmitter.nextEpochNonceStable(freeze, firstSlotNextEpoch, stab),
        "at the freeze point the next-epoch η is final");
    assertTrue(
        LeadershipScheduleEmitter.nextEpochNonceStable(
            firstSlotNextEpoch, firstSlotNextEpoch, stab),
        "at the boundary the next-epoch η is certainly final");

    assertEquals(
        freeze,
        LeadershipScheduleEmitter.nextEpochNonceStableFrom(firstSlotNextEpoch, stab),
        "the freeze point is firstSlotNextEpoch - stabilityWindow");
  }

  private static String utc(Instant t) {
    return java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
        .withZone(java.time.ZoneOffset.UTC)
        .format(t);
  }

  private static int countOccurrences(String haystack, String needle) {
    int n = 0;
    for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) {
      n++;
    }
    return n;
  }
}
