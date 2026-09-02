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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The <b>Leios ingest latency probe</b> — the instrument that says WHERE an announcing RB's {@code
 * [announce+3, announce+7]} vote window goes, so a proposed fix is validated on evidence rather
 * than plausibility. Every assertion here pins a number an operator reads off a live log line,
 * because an instrument that can produce a plausible-but-wrong number is worse than none.
 */
final class LeiosIngestProbeTest {

  /** magic-164: 1-second slots, so 1 slot == 1000 ms — "sl" and "s" must never be confused. */
  private static final SlotClock SLOTS_1S =
      new SlotClock(Instant.parse("2026-01-01T00:00:00Z"), Duration.ofSeconds(1));

  /** systemStart + 100 s — where slot 100 begins on {@link #SLOTS_1S}. */
  private static final long SLOT_100_START = Instant.parse("2026-01-01T00:01:40Z").toEpochMilli();

  @AfterEach
  void uninstall() {
    LeiosIngestProbe.install(null);
  }

  /** A probe writing its lines to a list, driven by a settable wall clock. */
  private static final class Harness {
    final List<String> lines = new ArrayList<>();
    final AtomicLong now = new AtomicLong(SLOT_100_START);
    final LeiosIngestProbe probe;

    Harness(boolean ingest, int ingestSample, int unknownSample, SlotClock clock) {
      this.probe =
          new LeiosIngestProbe(ingest, ingestSample, unknownSample, clock, now::get, lines::add);
    }

    Harness() {
      this(true, 1, 1, SLOTS_1S);
    }

    void at(long millisPastSlot100Start) {
      now.set(SLOT_100_START + millisPastSlot100Start);
    }

    /** The single emitted line (asserts exactly one). */
    String only() {
      assertEquals(1, lines.size(), "exactly one probe line: " + lines);
      return lines.get(0);
    }
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    b[0] = (byte) seed;
    b[1] = (byte) (seed >>> 8);
    b[2] = (byte) (seed >>> 16);
    return b;
  }

  private static byte[] poolId(int fill) {
    byte[] b = new byte[28];
    java.util.Arrays.fill(b, (byte) fill);
    return b;
  }

  /** Walk one RB through every stage at the given offsets (ms past its slot start). */
  private static void walk(Harness h, byte[] rbHash, long slot, long... offsets) {
    h.at(offsets[0]);
    h.probe.markNoticed(rbHash, slot);
    h.at(offsets[1]);
    h.probe.markFetched(rbHash);
    h.at(offsets[2]);
    h.probe.markApplied(rbHash, slot);
    h.at(offsets[3]);
    h.probe.markRegistered(rbHash, slot);
    h.at(offsets[4]);
    h.probe.markTipMatched(rbHash);
    h.at(offsets[5]);
    h.probe.markClosureGate(rbHash);
    h.at(offsets[6]);
    h.probe.markVoted(rbHash, slot + 5);
  }

  // -------------------------------------------------------------------------------------------
  // The latency breakdown
  // -------------------------------------------------------------------------------------------

  @Test
  void oneLinePerVotedRbCarriesEveryStageAsAbsoluteSlotsMillisAndDelta() {
    Harness h = new Harness();
    walk(h, rb(1), 100, 612, 1840, 1910, 1912, 2150, 3020, 3100);

    String line = h.only();
    assertTrue(line.contains("rb=010000000000"), line); // the first 12 hex chars of the rb hash
    assertTrue(line.contains("slot=100"), line);
    assertTrue(line.contains("out=voted"), line);
    assertTrue(line.contains("base=slot-start"), line);
    // absolute = ms past the ANNOUNCING slot's start; delta = ms since the previous stage.
    assertTrue(line.contains("noticed=0.61sl|612ms|d612ms"), line);
    assertTrue(line.contains("fetched=1.84sl|1840ms|d1228ms"), line);
    assertTrue(line.contains("applied=1.91sl|1910ms|d70ms"), line);
    assertTrue(line.contains("registered=1.91sl|1912ms|d2ms"), line);
    assertTrue(line.contains("tip=2.15sl|2150ms|d238ms"), line);
    assertTrue(line.contains("clos-gate=3.02sl|3020ms|d870ms"), line);
    assertTrue(line.contains("voted=3.10sl|3100ms|d80ms"), line);
    assertTrue(line.contains("vote-slot=105"), line);
  }

  @Test
  void aStageNeverObservedIsNotAvailableAndTheNextDeltaSpansIt() {
    Harness h = new Harness();
    h.at(500);
    h.probe.markNoticed(rb(2), 100);
    // No fetched/applied observation at all — a self-forged RB never rides the follow's fetch.
    h.at(900);
    h.probe.markRegistered(rb(2), 100);
    h.at(1000);
    h.probe.markVoted(rb(2), 101);

    String line = h.only();
    assertTrue(line.contains("fetched=n/a"), line);
    assertTrue(line.contains("applied=n/a"), line);
    // The delta bridges the gap: 900 − 500, never 900 − 0.
    assertTrue(line.contains("registered=0.90sl|900ms|d400ms"), line);
  }

  @Test
  void slotArithmeticUsesTheClockSlotLengthNotAHardcodedSecond() {
    SlotClock twoSecondSlots =
        new SlotClock(Instant.parse("2026-01-01T00:00:00Z"), Duration.ofSeconds(2));
    Harness h = new Harness(true, 1, 1, twoSecondSlots);
    // Slot 100 of a 2 s chain starts at systemStart + 200 s, not + 100 s.
    h.now.set(Instant.parse("2026-01-01T00:03:20Z").toEpochMilli() + 612);
    h.probe.markNoticed(rb(3), 100);
    h.probe.markVoted(rb(3), 101);

    assertTrue(h.only().contains("noticed=0.31sl|612ms"), h.only());
  }

  @Test
  void anOffsetBeforeTheSlotStartIsReportedNegativeNeverClamped() {
    Harness h = new Harness();
    h.at(-250); // a header seen a quarter-slot before its own slot began (skew / early forge)
    h.probe.markNoticed(rb(4), 100);
    h.at(100);
    h.probe.markVoted(rb(4), 100);

    assertTrue(h.only().contains("noticed=-0.25sl|-250ms|d-250ms"), h.only());
  }

  @Test
  void withoutASlotClockTheBaseIsTheFirstObservedStageAndTheLineSaysSo() {
    Harness h = new Harness(true, 1, 1, null);
    h.at(612);
    h.probe.markNoticed(rb(5), 100);
    h.at(1000);
    h.probe.markVoted(rb(5), 101);

    String line = h.only();
    assertTrue(line.contains("base=first-stage"), line);
    assertTrue(line.contains("noticed=0.00sl|0ms|d0ms"), line);
    assertTrue(line.contains("voted=0.39sl|388ms|d388ms"), line);
  }

  @Test
  void everyStageRecordsItsFirstObservationNotItsLast() {
    Harness h = new Harness();
    h.at(100);
    h.probe.markNoticed(rb(10), 100);
    h.at(200);
    h.probe.markTipMatched(rb(10));
    h.at(900); // the pulse re-observes the tip gate 4x a slot; the FIRST one is the answer
    h.probe.markTipMatched(rb(10));
    h.at(1000);
    h.probe.markVoted(rb(10), 103);

    assertTrue(h.only().contains("tip=0.20sl|200ms"), h.only());
  }

  @Test
  void aStageForAnRbNeverNoticedIsIgnoredRatherThanStartingAPhantomTrack() {
    Harness h = new Harness();
    h.probe.markTipMatched(rb(18)); // never noticed, never applied — no track to attach to
    h.probe.markVoted(rb(18), 103);
    assertTrue(h.lines.isEmpty(), h.lines.toString());
  }

  @Test
  void anAppliedRbNeverNoticedStillOpensATrackSoTheForgePathIsMeasured() {
    Harness h = new Harness();
    h.at(50);
    h.probe.markApplied(rb(19), 100); // self-forged / heal path: apply is the first sighting
    h.at(60);
    h.probe.markRegistered(rb(19), 100);
    h.at(70);
    h.probe.markVoted(rb(19), 103);

    String line = h.only();
    assertTrue(line.contains("noticed=n/a"), line);
    assertTrue(line.contains("applied=0.05sl|50ms|d50ms"), line);
  }

  // -------------------------------------------------------------------------------------------
  // Sampling and bounded state
  // -------------------------------------------------------------------------------------------

  @Test
  void samplingEmitsEveryNthVotedRbAndTheLineNamesTheRate() {
    Harness h = new Harness(true, 3, 1, SLOTS_1S);
    for (int i = 0; i < 7; i++) {
      h.probe.markNoticed(rb(100 + i), 100 + i);
      h.probe.markVoted(rb(100 + i), 100 + i);
    }
    assertEquals(3, h.lines.size(), h.lines.toString()); // votes 1, 4, 7
    assertTrue(h.lines.get(0).contains("slot=100"), h.lines.toString());
    assertTrue(h.lines.get(1).contains("slot=103"), h.lines.toString());
    assertTrue(h.lines.get(2).contains("slot=106"), h.lines.toString());
    assertTrue(h.lines.get(0).contains("sample=1/3"), h.lines.get(0));
  }

  @Test
  void aDisabledProbeRecordsNothingAndEmitsNothing() {
    Harness h = new Harness(false, 1, 1, SLOTS_1S);
    walk(h, rb(6), 100, 1, 2, 3, 4, 5, 6, 7);
    assertTrue(h.lines.isEmpty(), h.lines.toString());
  }

  @Test
  void trackingIsBoundedAndAnEvictedRegisteredRbIsReportedAsNoVote() {
    Harness h = new Harness();
    h.probe.markNoticed(rb(7), 100);
    h.probe.markRegistered(rb(7), 100); // an announcer that never votes
    for (int i = 0; i < LeiosIngestProbe.MAX_TRACKED; i++) {
      h.probe.markNoticed(rb(1000 + i), 200 + i); // push it out of the bounded tracker
    }
    assertEquals(1, h.lines.size(), h.lines.toString());
    assertTrue(h.lines.get(0).contains("out=no-vote"), h.lines.get(0));
    assertTrue(h.lines.get(0).contains("slot=100"), h.lines.get(0));
  }

  @Test
  void anEvictedRbThatNeverAnnouncedIsNotReported() {
    Harness h = new Harness();
    h.probe.markNoticed(rb(8), 100); // noticed but never registered — not an announcer
    for (int i = 0; i < LeiosIngestProbe.MAX_TRACKED; i++) {
      h.probe.markNoticed(rb(2000 + i), 300 + i);
    }
    assertTrue(h.lines.isEmpty(), h.lines.toString());
  }

  @Test
  void anRbIsReportedAtMostOnce() {
    Harness h = new Harness();
    h.probe.markNoticed(rb(9), 100);
    h.probe.markRegistered(rb(9), 100);
    h.probe.markVoted(rb(9), 103);
    h.probe.markVoted(rb(9), 104); // a second local seat votes the same RB
    for (int i = 0; i < LeiosIngestProbe.MAX_TRACKED; i++) {
      h.probe.markNoticed(rb(3000 + i), 400 + i);
    }
    assertEquals(1, h.lines.size(), h.lines.toString());
  }

  // -------------------------------------------------------------------------------------------
  // The unknown-rb sample: the settling measurement (today no log line carries the hash)
  // -------------------------------------------------------------------------------------------

  @Test
  void theUnknownRbSampleNamesTheRbTheVoterPoolAndTheSlot() {
    Harness h = new Harness();
    LeiosCommittee committee =
        LeiosCommittee.ofSeats(List.of(new LeiosCommittee.Member(poolId(0xAB), 10, 0)), 10, 10);
    h.probe.unknownRbVote(rb(11), 0, committee, 4242);

    String line = h.only();
    assertTrue(line.contains("leios-unknown-rb"), line);
    assertTrue(line.contains("rb=0b0000000000"), line);
    assertTrue(line.contains("voter=abababababab"), line);
    assertTrue(line.contains("slot=4242"), line);
    assertTrue(line.contains("t=2026-"), line);
  }

  @Test
  void anUnknownRbVoterOffTheCommitteeIsNamedBySeatNeverGuessed() {
    Harness h = new Harness();
    LeiosCommittee committee =
        LeiosCommittee.ofSeats(List.of(new LeiosCommittee.Member(poolId(0xAB), 10, 0)), 10, 10);
    h.probe.unknownRbVote(rb(12), 7, committee, 4242);

    assertTrue(h.only().contains("voter=seat:7"), h.only());
  }

  @Test
  void aNullCommitteeStillNamesTheSeat() {
    Harness h = new Harness();
    h.probe.unknownRbVote(rb(13), 3, null, 4242);
    assertTrue(h.only().contains("voter=seat:3"), h.only());
  }

  @Test
  void theUnknownRbSampleIsOneInNAndCarriesTheRunningTotal() {
    Harness h = new Harness(true, 1, 20, SLOTS_1S);
    for (int i = 0; i < 41; i++) {
      h.probe.unknownRbVote(rb(200 + i), 0, null, 5000 + i);
    }
    assertEquals(3, h.lines.size(), h.lines.toString()); // sightings 1, 21, 41
    assertTrue(h.lines.get(0).contains("sample=1/20"), h.lines.get(0));
    assertTrue(h.lines.get(0).contains("n=1"), h.lines.get(0));
    assertTrue(h.lines.get(1).contains("n=21"), h.lines.get(1));
    assertTrue(h.lines.get(2).contains("n=41"), h.lines.get(2));
  }

  @Test
  void unknownRbSamplingOffEmitsNothing() {
    Harness h = new Harness(true, 1, 0, SLOTS_1S);
    h.probe.unknownRbVote(rb(14), 0, null, 5000);
    assertTrue(h.lines.isEmpty(), h.lines.toString());
    assertFalse(h.probe.samplingUnknownRb());
  }

  // -------------------------------------------------------------------------------------------
  // The static gate: nothing runs, and nothing allocates, when no probe is installed
  // -------------------------------------------------------------------------------------------

  @Test
  void noProbeInstalledMeansEveryStaticEntryPointIsInert() {
    assertNull(LeiosIngestProbe.installed());
    assertFalse(LeiosIngestProbe.samplingUnknownRbVotes());
    LeiosIngestProbe.applied(rb(15), 100); // must not throw
    LeiosIngestProbe.registered(rb(15), 100);
    LeiosIngestProbe.tipMatched(rb(15));
    LeiosIngestProbe.closureGate(rb(15));
    LeiosIngestProbe.voted(rb(15), 103);
  }

  @Test
  void installRoutesTheStaticEntryPointsToTheProbeAndUninstallRestoresTheNoOp() {
    Harness h = new Harness();
    LeiosIngestProbe.install(h.probe);
    LeiosIngestProbe.applied(rb(16), 100);
    LeiosIngestProbe.registered(rb(16), 100);
    LeiosIngestProbe.voted(rb(16), 103);
    assertEquals(1, h.lines.size(), h.lines.toString());

    LeiosIngestProbe.install(null);
    LeiosIngestProbe.applied(rb(17), 100);
    LeiosIngestProbe.registered(rb(17), 100);
    LeiosIngestProbe.voted(rb(17), 103);
    assertEquals(1, h.lines.size(), h.lines.toString()); // unchanged
  }

  // -------------------------------------------------------------------------------------------
  // Property wiring — everything off by default
  // -------------------------------------------------------------------------------------------

  @Test
  void noPropertySetMeansNoProbeIsBuilt() {
    assertNull(LeiosIngestProbe.fromProperties(SLOTS_1S, System::getProperty));
  }

  @Test
  void theIngestPropertyBuildsAnIngestProbeWithTheDefaultSample() {
    LeiosIngestProbe p =
        LeiosIngestProbe.fromProperties(
            SLOTS_1S, k -> "cardano.bean.leios.probe.ingest".equals(k) ? "true" : null);
    assertEquals(LeiosIngestProbe.DEFAULT_SAMPLE, p.ingestSample());
    assertEquals(0, p.unknownRbSample()); // the other half stays off
  }

  @Test
  void theUnknownRbPropertyBuildsTheSamplerAloneWithoutIngestTracking() {
    LeiosIngestProbe p =
        LeiosIngestProbe.fromProperties(
            SLOTS_1S, k -> "cardano.bean.leios.probe.unknownRb".equals(k) ? "true" : null);
    assertEquals(LeiosIngestProbe.DEFAULT_SAMPLE, p.unknownRbSample());
    assertEquals(0, p.ingestSample());
  }

  @Test
  void anExplicitSampleOverridesTheDefaultAndAGarbageValueFallsBackToIt() {
    LeiosIngestProbe good =
        LeiosIngestProbe.fromProperties(
            SLOTS_1S,
            k ->
                switch (k) {
                  case "cardano.bean.leios.probe.ingest" -> "true";
                  case "cardano.bean.leios.probe.ingest.sample" -> "5";
                  default -> null;
                });
    assertEquals(5, good.ingestSample());

    LeiosIngestProbe bad =
        LeiosIngestProbe.fromProperties(
            SLOTS_1S,
            k ->
                switch (k) {
                  case "cardano.bean.leios.probe.ingest" -> "true";
                  case "cardano.bean.leios.probe.ingest.sample" -> "not-a-number";
                  default -> null;
                });
    assertEquals(LeiosIngestProbe.DEFAULT_SAMPLE, bad.ingestSample());
  }
}
