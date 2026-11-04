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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.LeadershipScheduleEmitter.PoolLeaders;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
    // Synthetic fixture labels and pool ids: the emitter echoes both verbatim, so the calendar
    // assembly is exercised identically whatever they are.
    List<PoolLeaders> leaders =
        List.of(
            new PoolLeaders("pool-a", "a1a1a1a1a1a1a1a1", List.of(115024658L, 115064724L)),
            new PoolLeaders("pool-b", "b2b2b2b2b2b2b2b2", List.of(115051677L)));

    String ics = LeadershipScheduleEmitter.buildIcal(1331, leaders, PREVIEW_START);

    assertTrue(ics.startsWith("BEGIN:VCALENDAR"), "valid iCalendar");
    assertTrue(ics.contains("X-WR-CALNAME:cardano-bean leader slots (epoch 1331)"), "epoch-scoped");
    assertEquals(3, countOccurrences(ics, "BEGIN:VEVENT"), "one VEVENT per leader slot (2+1)");
    assertTrue(ics.contains("SUMMARY:pool-a block (slot 115024658)"), "pool-a's first slot");
    assertTrue(ics.contains("SUMMARY:pool-b block (slot 115051677)"), "pool-b's slot");
    assertTrue(ics.contains("a1a1a1a1a1a1a1a1"), "the pool id is in the description");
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

  // ── #110/#111: a schedule may only be generated once the target epoch's η has frozen ──

  @Test
  void epochNonceIsStableOnlyFromTheFreezePoint() {
    long firstSlotTargetEpoch = 115_516_800L; // a representative Preview epoch boundary
    long stab = 80 * 432; // Preview randomness-stabilisation window: 80·k = 34560 slots
    long freeze = firstSlotTargetEpoch - stab; // 115_482_240

    // Early in the current epoch (a full epoch before the boundary) η is far from frozen.
    assertFalse(
        LeadershipScheduleEmitter.epochNonceStable(
            firstSlotTargetEpoch - 432_000L + 1_000L, firstSlotTargetEpoch, stab),
        "a full epoch before the boundary the target η is still evolving");
    // One slot before the freeze point a late block could still change it.
    assertFalse(
        LeadershipScheduleEmitter.epochNonceStable(freeze - 1, firstSlotTargetEpoch, stab),
        "one slot before the freeze point the target η is not yet final");

    // At the freeze point and beyond, η is frozen — the schedule is authoritative.
    assertTrue(
        LeadershipScheduleEmitter.epochNonceStable(freeze, firstSlotTargetEpoch, stab),
        "at the freeze point the target η is final");
    assertTrue(
        LeadershipScheduleEmitter.epochNonceStable(
            firstSlotTargetEpoch, firstSlotTargetEpoch, stab),
        "at the boundary the target η is certainly final");

    assertEquals(
        freeze,
        LeadershipScheduleEmitter.epochNonceStableFrom(firstSlotTargetEpoch, stab),
        "the freeze point is firstSlotOfTargetEpoch - stabilityWindow");
  }

  @Test
  void emitRefusesToGenerateAnUnfrozenSchedule(@TempDir Path dir) throws Exception {
    EpochSchedule preview = EpochSchedule.forNetwork("preview");
    long stab = 80 * 432; // Preview window (34560 slots)
    long nextEpoch = 1337;
    long firstSlotNext = preview.firstSlotOf(nextEpoch);
    Path out = dir.resolve("leadership-1337.ics");
    PoolDistributionSource noStake = e -> Optional.empty(); // never consulted (no pools)
    Ratio f = Ratio.of(1, 20);

    // Live slot one short of the freeze point: emit() must refuse — no compute, no file.
    LeadershipScheduleEmitter.Result refused =
        LeadershipScheduleEmitter.emit(
            out,
            nextEpoch,
            new byte[32],
            List.of(),
            noStake,
            preview,
            PREVIEW_START,
            f,
            firstSlotNext - stab - 1,
            stab);
    assertEquals(
        LeadershipScheduleEmitter.Result.WITHHELD_UNSTABLE,
        refused,
        "the generator refuses while the target η is unfrozen");
    assertFalse(Files.exists(out), "no schedule file is written when the generator refuses");

    // From the freeze point on, η is final: emit() generates (an empty calendar — no pools given).
    LeadershipScheduleEmitter.Result emitted =
        LeadershipScheduleEmitter.emit(
            out,
            nextEpoch,
            new byte[32],
            List.of(),
            noStake,
            preview,
            PREVIEW_START,
            f,
            firstSlotNext - stab,
            stab);
    assertEquals(
        LeadershipScheduleEmitter.Result.EMITTED, emitted, "it generates once the target η froze");
    assertTrue(Files.exists(out), "the schedule file is written once stable");
  }

  @Test
  void fOneEmitterSchedulesZeroStakeMemberButNotAbsentPool(@TempDir Path dir) throws Exception {
    Path keys = dir.resolve("pool");
    Files.createDirectories(keys);
    byte[] vrfSecret = Vrf.keypairFromSeed(new byte[Vrf.SEED_SIZE]).secretKey();
    byte[] coldVkey = new byte[32];
    coldVkey[0] = 7;
    byte[] poolId = Blake2b.hash224(coldVkey);
    writeEnvelope(
        keys.resolve("kes.skey"),
        new CborWriter()
            .writeBytes(Sum6Kes.serialize(Sum6Kes.genKey(new byte[Sum6Kes.SEED_SIZE])))
            .toByteArray());
    writeEnvelope(keys.resolve("vrf.skey"), new CborWriter().writeBytes(vrfSecret).toByteArray());
    writeEnvelope(
        keys.resolve("opcert.cert"),
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(4)
            .writeBytes(new byte[32])
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(new byte[64])
            .writeBytes(coldVkey)
            .toByteArray());

    EpochSchedule epochs = new EpochSchedule(10, 0, 0, 10);
    Path memberIcal = dir.resolve("member.ics");
    PoolDistribution memberZero =
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(poolId, new byte[32], 0, 1, 0)), 0);
    LeadershipScheduleEmitter.Result memberResult =
        LeadershipScheduleEmitter.emit(
            memberIcal,
            1,
            new byte[32],
            List.of(keys),
            epoch -> Optional.of(memberZero),
            epochs,
            PREVIEW_START,
            Ratio.ONE,
            8,
            2);
    assertEquals(LeadershipScheduleEmitter.Result.EMITTED, memberResult);
    assertEquals(10, countOccurrences(Files.readString(memberIcal), "BEGIN:VEVENT"));

    Path absentIcal = dir.resolve("absent.ics");
    PoolDistribution absent = new PoolDistribution(List.of(), 0);
    LeadershipScheduleEmitter.Result absentResult =
        LeadershipScheduleEmitter.emit(
            absentIcal,
            1,
            new byte[32],
            List.of(keys),
            epoch -> Optional.of(absent),
            epochs,
            PREVIEW_START,
            Ratio.ONE,
            8,
            2);
    assertEquals(LeadershipScheduleEmitter.Result.EMITTED, absentResult);
    assertEquals(0, countOccurrences(Files.readString(absentIcal), "BEGIN:VEVENT"));
  }

  private static void writeEnvelope(Path path, byte[] cbor) throws java.io.IOException {
    Files.writeString(path, "{\"cborHex\":\"" + HexFormat.of().formatHex(cbor) + "\"}");
  }

  /**
   * Regression (#197-adjacent, preprod 2026-07-18): the emitter's full-epoch VRF sweep (432,000
   * slots × N pools ≈ 690 s on preprod) must run on a dedicated <b>platform</b> daemon thread,
   * never a virtual one — a multi-second CPU sweep never yields, so on a virtual thread it pins a
   * carrier for the whole sweep. This is the exact rule {@link
   * com.zw3rk.bean.node.forge.LeadershipScheduleProvider} documents for its own sweep; the
   * epoch-302 ics emission was measured freezing block adoption for 693 s (11:34→11:45:38Z) while
   * running on the old virtual "leadership-ical" thread.
   */
  @Test
  void emitterLoopThreadIsPlatformDaemon() {
    Thread t = LeadershipScheduleEmitter.emitterLoopThread(() -> {});
    assertFalse(t.isVirtual(), "the ~690s VRF sweep must not pin a virtual-thread carrier");
    assertTrue(t.isDaemon(), "the emitter loop must not block JVM shutdown");
    assertEquals("leadership-ical", t.getName());
    assertFalse(t.isAlive(), "factory returns an unstarted thread — the caller starts it");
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
