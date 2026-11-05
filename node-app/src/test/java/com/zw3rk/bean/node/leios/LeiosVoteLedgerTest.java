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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/**
 * The per-announced-EB <b>vote ledger</b> (the ForgeAdoptionLedger pattern for committee votes):
 * every announced EB observed gets exactly one final CSV row that either records the cast vote
 * (path + seats) or a precisely classified miss reason with enough context for a per-EB RCA. The
 * headline metric is {@code votable EBs voted / votable EBs} — announcements first observed with
 * an already-expired window (catch-up/replay) are {@code CATCHUP_EXPIRED}, <em>not</em> votable,
 * so they never dilute the 100% goal.
 *
 * <p>Rows are finalized when the vote window closes ({@code announce+8} on the respin net) —
 * never earlier, because a late closure still inside the window flips the row to voted. A row
 * whose closure never arrived is additionally held for a bounded grace (the throwaway ladder's
 * salvage rungs land ~30–40 s after the announce) so a late closure is attributed as {@code
 * TOO_LATE_CLOSURE} (with its acquisition path + slot) instead of an ambiguous timeout.
 */
final class LeiosVoteLedgerTest {

  /** The respin params the live magic-164 path uses: window [announce+3, announce+7]. */
  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static final HexFormat HEX = HexFormat.of();

  /** A distinct 32-byte hash per seed (4-byte seed — collision-free across wide seed ranges). */
  private static byte[] hash32(int seed, byte tag) {
    byte[] b = new byte[32];
    b[0] = (byte) seed;
    b[1] = (byte) (seed >>> 8);
    b[2] = (byte) (seed >>> 16);
    b[3] = tag;
    return b;
  }

  private static byte[] rb(int seed) {
    return hash32(seed, (byte) 1);
  }

  private static byte[] eb(int seed) {
    return hash32(seed, (byte) 2);
  }

  /** A ledger writing rows to an in-memory list (the ForgeAdoptionLedger test-sink seam). */
  private static final class Harness {
    final List<String> rows = new CopyOnWriteArrayList<>();
    final LeiosVoteLedger ledger =
        new LeiosVoteLedger(
            PARAMS, rows::add, Clock.fixed(Instant.parse("2026-07-18T00:00:00Z"), ZoneOffset.UTC));

    /** The parsed fields of the single row written for {@code rbHash} (asserts exactly one). */
    String[] onlyRowFor(byte[] rbHash) {
      String hex = HEX.formatHex(rbHash);
      List<String> matching = rows.stream().filter(r -> r.contains(hex)).toList();
      assertEquals(1, matching.size(), "exactly one ledger row for rb " + hex + ": " + rows);
      return matching.get(0).trim().split(",", -1);
    }
  }

  // Column indices of the CSV schema (see LeiosVoteLedger.CSV_HEADER).
  private static final int ANNOUNCE_SLOT = 1;
  private static final int RB_HASH = 2;
  private static final int EB_HASH = 3;
  private static final int SEEN_SLOT = 4;
  private static final int IN_WINDOW = 5;
  private static final int CLOSURE_PATH = 6;
  private static final int CLOSURE_AT_SLOT = 7;
  private static final int VOTABLE = 8;
  private static final int VOTED = 9;
  private static final int SEATS_SIGNED = 10;
  private static final int MISS_REASON = 11;
  private static final int DETAIL = 12;

  @Test
  void votableEbVotedRecordsPathSeatsAndNoMissReason() {
    Harness h = new Harness();
    byte[] rbHash = rb(1);
    byte[] ebHash = eb(1);
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(rbHash, ebHash, 100);
    h.ledger.onSlot(103);
    h.ledger.closureAcquired(new DemoPoint(100, ebHash), "OFFER"); // the standing on-offer pull
    h.ledger.onSlot(104);
    h.ledger.onVoteCast(rbHash, 4);
    h.ledger.onVoteCast(rbHash, 7); // two of bean's committee seats signed
    h.ledger.onSlot(108); // the window [103,107] closed — the row finalizes now

    String[] row = h.onlyRowFor(rbHash);
    assertEquals("100", row[ANNOUNCE_SLOT]);
    assertEquals(HEX.formatHex(rbHash), row[RB_HASH]);
    assertEquals(HEX.formatHex(ebHash), row[EB_HASH]);
    assertEquals("100", row[SEEN_SLOT]);
    assertEquals("true", row[IN_WINDOW]);
    assertEquals("OFFER", row[CLOSURE_PATH]);
    assertEquals("103", row[CLOSURE_AT_SLOT]);
    assertEquals("true", row[VOTABLE]);
    assertEquals("true", row[VOTED]);
    assertEquals("2", row[SEATS_SIGNED]);
    assertEquals("", row[MISS_REASON], "a voted row carries no miss reason");
  }

  @Test
  void rowsFinalizeOnlyAtWindowCloseNeverEarlier() {
    Harness h = new Harness();
    byte[] rbHash = rb(2);
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(rbHash, eb(2), 100);
    h.ledger.onSlot(107);
    h.ledger.closureAcquired(new DemoPoint(100, eb(2)), "LADDER_3"); // late but IN-window
    h.ledger.onVoteCast(rbHash, 0); // the deadline-slot vote the late closure enabled
    h.ledger.onSlot(107);
    assertEquals(List.of(), h.rows, "the window is still open at announce+7 — no row yet");
    h.ledger.onSlot(108);
    String[] row = h.onlyRowFor(rbHash);
    assertEquals("true", row[VOTED], "the late in-window closure flipped the row to voted");
    assertEquals("LADDER_3", row[CLOSURE_PATH]);
  }

  @Test
  void catchUpExpiredWindowIsNotVotableAndNotAMiss() {
    Harness h = new Harness();
    byte[] rbHash = rb(3);
    h.ledger.onSlot(500); // wall clock far past the announce
    h.ledger.onAnnouncement(rbHash, eb(3), 100); // catch-up/replay observation
    h.ledger.onSlot(500);

    String[] row = h.onlyRowFor(rbHash);
    assertEquals("500", row[SEEN_SLOT]);
    assertEquals("false", row[IN_WINDOW]);
    assertEquals("false", row[VOTABLE], "an expired window was never actionable");
    assertEquals("CATCHUP_EXPIRED", row[MISS_REASON]);
    assertTrue(
        h.ledger.summaryLine().contains("votable=0 voted=0"),
        "catch-up rows stay out of the votable denominator: " + h.ledger.summaryLine());
  }

  @Test
  void ladderExhaustedClassifiesNoClosureLadderExhausted() {
    Harness h = new Harness();
    byte[] rbHash = rb(4);
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(rbHash, eb(4), 100);
    h.ledger.onSlot(105);
    h.ledger.ladderExhausted(new DemoPoint(100, eb(4))); // every throwaway rung failed
    h.ledger.onSlot(108);

    String[] row = h.onlyRowFor(rbHash);
    assertEquals("NO_CLOSURE_LADDER_EXHAUSTED", row[MISS_REASON]);
    assertEquals("NONE", row[CLOSURE_PATH]);
    assertEquals("", row[CLOSURE_AT_SLOT]);
    assertEquals("true", row[VOTABLE], "a real miss — it counts against the 100% goal");
    assertEquals("false", row[VOTED]);
  }

  @Test
  void closureLandingAfterTheDeadlineClassifiesTooLateClosure() {
    Harness h = new Harness();
    byte[] rbHash = rb(5);
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(rbHash, eb(5), 100);
    h.ledger.onSlot(108); // window closed, closure still absent — held for the salvage grace
    assertEquals(List.of(), h.rows, "an unresolved no-closure row waits for the salvage rungs");
    h.ledger.closureAcquired(new DemoPoint(100, eb(5)), "LADDER_4"); // lands at window+1
    h.ledger.onSlot(109);

    String[] row = h.onlyRowFor(rbHash);
    assertEquals("TOO_LATE_CLOSURE", row[MISS_REASON]);
    assertEquals("LADDER_4", row[CLOSURE_PATH]);
    assertEquals("108", row[CLOSURE_AT_SLOT]);
    assertEquals("true", row[VOTABLE]);
  }

  @Test
  void noClosureByGraceExpiryClassifiesNoClosureTimeout() {
    Harness h = new Harness();
    byte[] rbHash = rb(6);
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(rbHash, eb(6), 100);
    long lastHeld = 100 + 8 + LeiosVoteLedger.LATE_CLOSURE_GRACE_SLOTS - 1;
    h.ledger.onSlot(lastHeld);
    assertEquals(List.of(), h.rows, "still inside the salvage grace — held");
    h.ledger.onSlot(lastHeld + 1);

    String[] row = h.onlyRowFor(rbHash);
    assertEquals("NO_CLOSURE_TIMEOUT", row[MISS_REASON]);
    assertEquals("NONE", row[CLOSURE_PATH]);
    assertEquals("true", row[VOTABLE]);
  }

  @Test
  void inWindowClosureButNoVoteClassifiesOtherWithTheServiceGateDetail() {
    Harness h = new Harness();
    byte[] rbHash = rb(7);
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(rbHash, eb(7), 100);
    h.ledger.onSlot(103);
    h.ledger.closureAcquired(new DemoPoint(100, eb(7)), "OFFER");
    // The service sweep classifies the missed window at announce+8, BEFORE the same tick's
    // onSlot finalize (the onVoteTick ordering) — its gate label rides the detail column.
    // "window-missed" (tip still the announcer, gates just never aligned) is a genuine
    // actionable OTHER; the moved-past labels are spec non-votes (tests below).
    h.ledger.onMissClassified(rbHash, "window-missed");
    h.ledger.onSlot(108);

    String[] row = h.onlyRowFor(rbHash);
    assertEquals("OTHER", row[MISS_REASON]);
    assertTrue(
        row[DETAIL].contains("window-missed"),
        "the service gate classification is the RCA detail: " + row[DETAIL]);
    assertEquals("true", row[VOTABLE]);
  }

  /** Announce at 100, first seen at {@code seenAt}, closure held then, row finalized. */
  private static String[] lateSighting(Harness h, int seed, long seenAt, String svc, boolean vote) {
    byte[] rbHash = rb(seed);
    h.ledger.onSlot(seenAt);
    h.ledger.onAnnouncement(rbHash, eb(seed), 100);
    h.ledger.closureAcquired(new DemoPoint(100, eb(seed)), "OFFER");
    if (vote) {
      h.ledger.onVoteCast(rbHash, 4);
    }
    if (svc != null) {
      h.ledger.onMissClassified(rbHash, svc);
    }
    h.ledger.onSlot(108);
    return h.onlyRowFor(rbHash);
  }

  @Test
  void firstSeenInDeadlineSlotWindowMissedIsLateAnnounceSpecNonVote() {
    // Live 2026-10-24: announce 520866 first reached us in its deadline slot 520873 (+7).
    Harness h = new Harness();
    String[] row = lateSighting(h, 40, 107, "window-missed", false);
    assertEquals("LATE_ANNOUNCE", row[MISS_REASON]);
    assertEquals("false", row[VOTABLE]);
    assertTrue(row[DETAIL].contains("window-missed"), row[DETAIL]);
    String summary = h.ledger.summaryLine();
    assertTrue(summary.contains("votable=0 voted=0"), summary);
    assertTrue(summary.contains("shutdown=0 late-announce=1"), summary);
    assertTrue(summary.contains("other=0"), summary);
  }

  @Test
  void firstSeenOneSlotBeforeDeadlineWindowMissedStaysActionableOther() {
    Harness h = new Harness();
    String[] row = lateSighting(h, 41, 106, "window-missed", false);
    assertEquals("OTHER", row[MISS_REASON]);
    assertEquals("true", row[VOTABLE]);
    String summary = h.ledger.summaryLine();
    assertTrue(summary.contains("late-announce=0"), summary);
    assertTrue(summary.contains("other=1"), summary);
  }

  @Test
  void firstSeenInDeadlineSlotNoLocalSeatStaysOther() {
    Harness h = new Harness();
    String[] row = lateSighting(h, 42, 107, "no-local-seat", false);
    assertEquals("OTHER", row[MISS_REASON]);
    assertEquals("true", row[VOTABLE]);
  }

  @Test
  void firstSeenInDeadlineSlotButVotedIsAVotedRow() {
    Harness h = new Harness();
    String[] row = lateSighting(h, 43, 107, "window-missed", true);
    assertEquals("", row[MISS_REASON]);
    assertEquals("true", row[VOTED]);
    assertTrue(h.ledger.summaryLine().contains("late-announce=0"), h.ledger.summaryLine());
  }

  @Test
  void chainMovedPastTipNotAnnouncerIsASpecNonVoteNotAMiss() {
    // Upstream LeiosVoting.hs: tip-equality is the deliberate current voting rule, and
    // ChainTipDoesNotAnnounce ("the chain has moved past the announcer") is a LEGITIMATE
    // enumerated non-vote — so a tip-not-announcer window is protocol-prescribed, NOT a miss,
    // and must stay out of the votable denominator exactly like CATCHUP_EXPIRED.
    Harness h = new Harness();
    byte[] rbHash = rb(30);
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(rbHash, eb(30), 100);
    h.ledger.onSlot(103);
    h.ledger.closureAcquired(new DemoPoint(100, eb(30)), "OFFER");
    h.ledger.onMissClassified(rbHash, "tip-not-announcer");
    h.ledger.onSlot(108);

    String[] row = h.onlyRowFor(rbHash);
    assertEquals("CHAIN_MOVED_PAST", row[MISS_REASON]);
    assertEquals("false", row[VOTABLE], "a spec-prescribed non-vote never dilutes the metric");
    assertTrue(row[DETAIL].contains("tip-not-announcer"), row[DETAIL]);
    String summary = h.ledger.summaryLine();
    assertTrue(summary.contains("votable=0 voted=0"), summary);
    assertTrue(summary.contains("moved-past=1"), summary);
  }

  @Test
  void chainMovedPastWindowMissedTipMovedVariantIsASpecNonVote() {
    // The window-missed variant where the tip moved past the announcer BEFORE closure+tip ever
    // aligned (the sweep's refined "window-missed-tip-moved" label) — same spec non-vote.
    Harness h = new Harness();
    byte[] rbHash = rb(31);
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(rbHash, eb(31), 100);
    h.ledger.onSlot(105);
    h.ledger.closureAcquired(new DemoPoint(100, eb(31)), "LADDER_2");
    h.ledger.onMissClassified(rbHash, "window-missed-tip-moved");
    h.ledger.onSlot(108);

    String[] row = h.onlyRowFor(rbHash);
    assertEquals("CHAIN_MOVED_PAST", row[MISS_REASON]);
    assertEquals("false", row[VOTABLE]);
    assertTrue(row[DETAIL].contains("window-missed-tip-moved"), row[DETAIL]);
  }

  @Test
  void noClosureWithTipNeverAnnouncer_classifiesChainMovedPast() {
    // A window whose tip NEVER matched the announcer is spec-excluded (ChainTipDoesNotAnnounce),
    // regardless of whether a closure ever showed up — classification order must test the
    // moved-past gate BEFORE the closure-missing branches, or a legitimate non-vote is
    // misclassified as an actionable NO_CLOSURE_TIMEOUT.
    Harness h = new Harness();
    byte[] rbHash = rb(32);
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(rbHash, eb(32), 100);
    h.ledger.onMissClassified(rbHash, "tip-not-announcer");
    // The closure never arrives — an unresolved no-closure row is held for the full salvage
    // grace (same as the NO_CLOSURE_TIMEOUT case) before it finalizes.
    long lastHeld = 100 + 8 + LeiosVoteLedger.LATE_CLOSURE_GRACE_SLOTS - 1;
    h.ledger.onSlot(lastHeld);
    assertEquals(List.of(), h.rows, "still inside the salvage grace — held");
    h.ledger.onSlot(lastHeld + 1);

    String[] row = h.onlyRowFor(rbHash);
    assertEquals("CHAIN_MOVED_PAST", row[MISS_REASON]);
    assertEquals("false", row[VOTABLE], "a spec-prescribed non-vote never dilutes the metric");
    assertTrue(row[DETAIL].contains("tip-not-announcer"), row[DETAIL]);
  }

  @Test
  void unknownRbSightingSurvivingTheGraceWritesOneRowPerRb() {
    // A peer vote can RACE bean's own announcement observation by seconds (5/11 audited
    // UNKNOWN_RB rows were such phantoms) — a sighting is buffered for a short grace and only a
    // survivor (still unannounced) becomes the permanent follow-gap row.
    Harness h = new Harness();
    byte[] rbHash = rb(8);
    h.ledger.onSlot(200);
    h.ledger.onUnknownRbVote(rbHash);
    h.ledger.onUnknownRbVote(rbHash); // a second peer vote for the same unknown RB — deduped
    h.ledger.onSlot(200 + LeiosVoteLedger.UNKNOWN_RB_GRACE_SLOTS - 1);
    assertEquals(List.of(), h.rows, "inside the grace — no row yet (the announce may still land)");
    h.ledger.onSlot(200 + LeiosVoteLedger.UNKNOWN_RB_GRACE_SLOTS); // grace over, still unannounced

    String[] row = h.onlyRowFor(rbHash);
    assertEquals("", row[ANNOUNCE_SLOT], "the announce slot is unknown — that IS the follow gap");
    assertEquals("UNKNOWN_RB", row[MISS_REASON]);
    assertEquals("false", row[VOTABLE]);
    assertEquals("200", row[SEEN_SLOT], "the sighting slot, not the grace-expiry slot");
  }

  @Test
  void unknownRbSightingReconciledByAnnouncementInGraceWritesNoPhantomRow() {
    Harness h = new Harness();
    byte[] rbHash = rb(35);
    h.ledger.onSlot(200);
    h.ledger.onUnknownRbVote(rbHash); // the peer vote raced our announcement observation ...
    h.ledger.onSlot(201);
    h.ledger.onAnnouncement(rbHash, eb(35), 199); // ... which lands seconds later, inside grace
    h.ledger.onSlot(203);
    h.ledger.closureAcquired(new DemoPoint(199, eb(35)), "OFFER");
    h.ledger.onVoteCast(rbHash, 2); // bean voted the SAME rb — the sighting was a phantom
    h.ledger.onSlot(260); // window + grace long past

    String[] row = h.onlyRowFor(rbHash); // exactly ONE row: the real one, no phantom UNKNOWN_RB
    assertEquals("true", row[VOTED]);
    assertEquals("", row[MISS_REASON]);
    assertTrue(
        row[DETAIL].contains("vote-preceded-announce"),
        "the race is annotated on the real row: " + row[DETAIL]);
  }

  // -------------------------------------------------------------------------------------------
  // Retro-resolution: how much of UNKNOWN_RB is pure ingest lag, and what grace would have sufficed
  // -------------------------------------------------------------------------------------------

  @Test
  void anAnnouncementForAnAlreadyWrittenUnknownRbRowIsCountedAsRetroResolved() {
    // The grace (3 slots) is shorter than bean's real 4-6 slot announcement lag, so a row is
    // written and the announcement lands AFTER it. Nothing unwrites the row — but the lateness is
    // the measurement: it is exactly the grace that WOULD have cancelled the phantom.
    Harness h = new Harness();
    byte[] rbHash = rb(70);
    h.ledger.onSlot(200);
    h.ledger.onUnknownRbVote(rbHash);
    h.ledger.onSlot(203); // grace over — the UNKNOWN_RB row is written
    assertEquals(1, h.rows.size(), h.rows.toString());

    h.ledger.onSlot(206);
    h.ledger.onAnnouncement(rbHash, eb(70), 201); // our observation, 6 slots after the sighting

    String summary = h.ledger.summaryLine();
    assertTrue(summary.contains("retro-resolved-unknown-rb: n=1"), summary);
    assertTrue(summary.contains("late-slots avg=6.0 max=6"), summary);
    assertTrue(summary.contains("avg=6.0"), summary);
  }

  @Test
  void theRetroResolvedAnnouncementsOwnRowSaysHowLateItWas() {
    Harness h = new Harness();
    byte[] rbHash = rb(71);
    h.ledger.onSlot(200);
    h.ledger.onUnknownRbVote(rbHash);
    h.ledger.onSlot(203);
    h.ledger.onSlot(205);
    h.ledger.onAnnouncement(rbHash, eb(71), 204);
    // Window [207,211] closes at 212; a no-closure row is then held out the salvage grace.
    h.ledger.onSlot(212 + LeiosVoteLedger.LATE_CLOSURE_GRACE_SLOTS);

    List<String> real = h.rows.stream().filter(r -> !r.contains("UNKNOWN_RB")).toList();
    assertEquals(1, real.size(), h.rows.toString());
    String detail = real.get(0).trim().split(",", -1)[DETAIL];
    assertTrue(detail.contains("retro-resolved-unknown-rb-after=5slots"), detail);
  }

  @Test
  void theRetroResolvedMaxIsTheGraceThatWouldHaveSufficedForEveryPhantom() {
    Harness h = new Harness();
    h.ledger.onSlot(200);
    h.ledger.onUnknownRbVote(rb(72));
    h.ledger.onUnknownRbVote(rb(73));
    h.ledger.onSlot(203); // both rows written
    h.ledger.onSlot(207);
    h.ledger.onAnnouncement(rb(72), eb(72), 206); // 7 slots late
    h.ledger.onSlot(209);
    h.ledger.onAnnouncement(rb(73), eb(73), 208); // 9 slots late

    String summary = h.ledger.summaryLine();
    assertTrue(summary.contains("retro-resolved-unknown-rb: n=2"), summary);
    assertTrue(summary.contains("late-slots avg=8.0 max=9"), summary);
    assertTrue(summary.contains("avg=8.0"), summary);
  }

  @Test
  void anAnnouncementThatBeatTheGraceIsAPhantomCancellationNotARetroResolution() {
    Harness h = new Harness();
    byte[] rbHash = rb(74);
    h.ledger.onSlot(200);
    h.ledger.onUnknownRbVote(rbHash);
    h.ledger.onSlot(201);
    h.ledger.onAnnouncement(rbHash, eb(74), 199); // inside the grace — no row was ever written

    String summary = h.ledger.summaryLine();
    assertFalse(summary.contains("retro-resolved"), summary);
  }

  @Test
  void anIdempotentReDeliveryOfTheAnnouncementDoesNotDoubleCountTheRetroResolution() {
    Harness h = new Harness();
    byte[] rbHash = rb(75);
    h.ledger.onSlot(200);
    h.ledger.onUnknownRbVote(rbHash);
    h.ledger.onSlot(203);
    h.ledger.onSlot(206);
    h.ledger.onAnnouncement(rbHash, eb(75), 205);
    h.ledger.onAnnouncement(rbHash, eb(75), 205); // the adoption path re-delivers freely

    assertTrue(h.ledger.summaryLine().contains("retro-resolved-unknown-rb: n=1"),
        h.ledger.summaryLine());
  }

  @Test
  void aSummaryWithNoRetroResolutionCarriesNoRetroFragment() {
    Harness h = new Harness();
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(rb(76), eb(76), 100);
    assertFalse(h.ledger.summaryLine().contains("retro-resolved"), h.ledger.summaryLine());
  }

  @Test
  void unknownRbGraceBufferIsBoundedOverflowFinalizesTheEldestSighting() {
    Harness h = new Harness();
    h.ledger.onSlot(300);
    int overflow = LeiosVoteLedger.MAX_UNKNOWN_PENDING + 5;
    for (int i = 0; i < overflow; i++) {
      h.ledger.onUnknownRbVote(rb(5000 + i));
    }
    assertEquals(5, h.rows.size(), "overflowed sightings finalize immediately (bounded buffer)");
    assertTrue(
        h.rows.stream().allMatch(r -> r.contains("UNKNOWN_RB")),
        "an evicted sighting is still accounted as a follow-gap row: " + h.rows);
  }

  @Test
  void noClosureRowCarriesTheNetworkTallyAtDeadline() {
    // Fix 3: a NO_CLOSURE row self-documents whether the closure failure was bean-local or
    // network-wide — the sweep's tally snapshot at deadline passage (best-tally % + signers)
    // rides the detail column (everyone near 0% ⇒ a network diffusion failure).
    Harness h = new Harness();
    byte[] rbHash = rb(50);
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(rbHash, eb(50), 100);
    h.ledger.onSlot(105);
    h.ledger.ladderExhausted(new DemoPoint(100, eb(50)));
    h.ledger.onTallyAtDeadline(rbHash, 0.412, 7); // the sweep fires this at deadline passage
    h.ledger.onSlot(108);

    String[] row = h.onlyRowFor(rbHash);
    assertEquals("NO_CLOSURE_LADDER_EXHAUSTED", row[MISS_REASON]);
    assertTrue(
        row[DETAIL].contains("tally@deadline=41.2%/7-signers"),
        "the network tally at deadline is the RCA context: " + row[DETAIL]);
  }

  @Test
  void votedRowDoesNotCarryTheTallyDetail() {
    // Negative: the tally stamp is NO_CLOSURE-scoped — a voted row's detail stays clean.
    Harness h = new Harness();
    byte[] rbHash = rb(51);
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(rbHash, eb(51), 100);
    h.ledger.onSlot(103);
    h.ledger.closureAcquired(new DemoPoint(100, eb(51)), "OFFER");
    h.ledger.onVoteCast(rbHash, 1);
    h.ledger.onTallyAtDeadline(rbHash, 0.9, 12);
    h.ledger.onSlot(108);

    String[] row = h.onlyRowFor(rbHash);
    assertEquals("true", row[VOTED]);
    assertTrue(!row[DETAIL].contains("tally@deadline"), row[DETAIL]);
  }

  @Test
  void shutdownFlushesAnOpenWindowAsShutdownAndAVotedRowAsVoted() {
    Harness h = new Harness();
    byte[] open = rb(9);
    byte[] votedRb = rb(10);
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(open, eb(9), 100);
    h.ledger.onAnnouncement(votedRb, eb(10), 100);
    h.ledger.onSlot(104);
    h.ledger.onVoteCast(votedRb, 2);
    h.ledger.onShutdown(); // mid-window stop: no more votes possible

    String[] openRow = h.onlyRowFor(open);
    assertEquals("SHUTDOWN", openRow[MISS_REASON]);
    assertEquals("false", openRow[VOTABLE], "a truncated window never had its full chance");
    String[] votedRow = h.onlyRowFor(votedRb);
    assertEquals("true", votedRow[VOTED]);
    assertEquals("1", votedRow[SEATS_SIGNED]);
  }

  @Test
  void pendingStateIsBoundedEvictedRowsAreStillWritten() {
    Harness h = new Harness();
    h.ledger.onSlot(100);
    int overflow = LeiosVoteLedger.MAX_PENDING + 10;
    for (int i = 0; i < overflow; i++) {
      h.ledger.onAnnouncement(rb(100 + i), eb(100 + i), 100 + i);
    }
    assertTrue(
        h.ledger.pendingCount() <= LeiosVoteLedger.MAX_PENDING,
        "pending state stays bounded, got " + h.ledger.pendingCount());
    assertEquals(
        overflow,
        h.rows.size() + h.ledger.pendingCount(),
        "every announced EB is accounted: still pending or written (evicted)");
    assertTrue(h.rows.stream().allMatch(r -> r.contains("evicted")), "evictions are self-labelled");
  }

  @Test
  void summaryLineCarriesTheHeadlineMetricAndMissBreakdown() {
    Harness h = new Harness();
    byte[] votedRb = rb(20);
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(votedRb, eb(20), 100);
    h.ledger.onSlot(104);
    h.ledger.closureAcquired(new DemoPoint(100, eb(20)), "OFFER");
    h.ledger.onVoteCast(votedRb, 1);
    byte[] missedRb = rb(21);
    h.ledger.onAnnouncement(missedRb, eb(21), 101);
    h.ledger.onSlot(105);
    h.ledger.ladderExhausted(new DemoPoint(101, eb(21)));
    h.ledger.onSlot(110); // both windows closed (100→108, 101→109)

    String summary = h.ledger.summaryLine();
    assertTrue(summary.contains("votable=2 voted=1"), summary);
    assertTrue(summary.contains("no-closure-exhausted=1"), summary);
  }

  // ---- vote-time closure check evidence (onClosureCheck) ---------------------

  @Test
  void votedRowCarriesTheClosureCheckNoteWithCommaSanitization() {
    // MONITOR only ever checks AFTER a vote has already left, so a voted row carrying an INVALID
    // note is the realistic MONITOR shape — the note is a measurement, not a miss reason.
    Harness h = new Harness();
    byte[] rbHash = rb(60);
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(rbHash, eb(60), 100);
    h.ledger.onSlot(103);
    h.ledger.closureAcquired(new DemoPoint(100, eb(60)), "OFFER");
    h.ledger.onVoteCast(rbHash, 1);
    h.ledger.onClosureCheck(
        rbHash, LeiosVoteClosureCheck.Status.INVALID, false, "bad, witness", 2_500);
    h.ledger.onSlot(108);

    String[] row = h.onlyRowFor(rbHash);
    assertEquals(13, row.length, "a sanitized note must never introduce a stray CSV column");
    assertEquals("true", row[VOTED]);
    assertEquals("", row[MISS_REASON], "MONITOR never turns a cast vote into a miss");
    assertTrue(
        row[DETAIL].contains("closure-check=would-refuse(bad; witness)"),
        "the comma is sanitized to a semicolon so it cannot shift a CSV column: " + row[DETAIL]);
    assertTrue(row[DETAIL].contains("ms"), row[DETAIL]);
  }

  @Test
  void closureInvalidClassifiesOutsideTheVotableDenominator() {
    // ENFORCE refused the window before the seat gate ever ran (see LeiosProducerService); the
    // ledger must classify it as a CORRECT refusal, not an actionable miss to chase.
    Harness h = new Harness();
    byte[] rbHash = rb(61);
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(rbHash, eb(61), 100);
    h.ledger.onSlot(103);
    h.ledger.closureAcquired(new DemoPoint(100, eb(61)), "OFFER");
    h.ledger.onMissClassified(rbHash, "closure-invalid");
    h.ledger.onSlot(108);

    String[] row = h.onlyRowFor(rbHash);
    assertEquals("CLOSURE_INVALID", row[MISS_REASON]);
    assertEquals("false", row[VOTED]);
    assertEquals(
        "false", row[VOTABLE], "refusing to help certify an invalid EB is correct, not a miss");
  }

  @Test
  void summaryLineCarriesTheClosureCheckBlock() {
    Harness h = new Harness();
    byte[] votedRb = rb(62);
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(votedRb, eb(62), 100);
    h.ledger.onSlot(103);
    h.ledger.closureAcquired(new DemoPoint(100, eb(62)), "OFFER");
    h.ledger.onVoteCast(votedRb, 1);
    h.ledger.onClosureCheck(votedRb, LeiosVoteClosureCheck.Status.VALID, false, "", 500);

    byte[] refusedRb = rb(63);
    h.ledger.onAnnouncement(refusedRb, eb(63), 101);
    h.ledger.onSlot(104);
    h.ledger.closureAcquired(new DemoPoint(101, eb(63)), "OFFER");
    h.ledger.onMissClassified(refusedRb, "closure-invalid");
    h.ledger.onClosureCheck(refusedRb, LeiosVoteClosureCheck.Status.INVALID, true, "bad", 800);
    h.ledger.onSlot(110); // both windows closed (100→108, 101→109)

    String summary = h.ledger.summaryLine();
    assertTrue(summary.contains("closure-check: checked=2 would-refuse=1"), summary);
  }

  /**
   * rc-2026w44: a row closes when the vote gate's governed window does. With key 41 = 3800 ms the
   * deadline slot is announce+6 (onset + 6.8 s), so the row finalizes at announce+7 — the slot the
   * fixed rc-2026w43 window still counted as open.
   */
  @Test
  void aRowClosesWithTheGovernedWindowTheProducerJudges() {
    Harness h = new Harness();
    LeiosParams f6 =
        LeiosParams.fromDijkstraGenesis(
            1000, 3800, 6800, 500, 3, 4, 308_000, 2_000_000, 90_112, 1000);
    java.util.List<Long> asked = new CopyOnWriteArrayList<>();
    h.ledger.setDeadlineSource(
        (announceSlot, ebHash) -> {
          asked.add(announceSlot);
          return f6.voteDeadlineSlot(announceSlot);
        });
    byte[] rbHash = rb(900);
    h.ledger.onSlot(100);
    h.ledger.onAnnouncement(rbHash, eb(900), 100);
    h.ledger.closureAcquired(new DemoPoint(100, eb(900)), "OFFER");
    h.ledger.onSlot(106);
    assertTrue(h.rows.isEmpty(), "announce+6 is still the window: " + h.rows);
    h.ledger.onSlot(107);
    assertEquals("100", h.onlyRowFor(rbHash)[ANNOUNCE_SLOT], "closed at announce+7");
    assertTrue(asked.contains(100L), "the ledger asked the producer's window");

    // (−) the default source, the boot parameters' governed window [announce+3, announce+7]
    Harness d = new Harness();
    byte[] rb2 = rb(901);
    d.ledger.onSlot(100);
    d.ledger.onAnnouncement(rb2, eb(901), 100);
    d.ledger.closureAcquired(new DemoPoint(100, eb(901)), "OFFER");
    d.ledger.onSlot(107);
    assertTrue(d.rows.isEmpty(), "the live window still holds at announce+7: " + d.rows);
    d.ledger.onSlot(108);
    assertEquals("100", d.onlyRowFor(rb2)[ANNOUNCE_SLOT]);
  }
}
