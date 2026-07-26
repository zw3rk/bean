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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The per-miss RCA helper ({@code gradle :node-ops-tools:voteMisses}) over the vote-ledger CSV: prints
 * each <b>non-catch-up</b> miss with its full row context (the per-EB RCA starting point the
 * owner standard demands) plus the headline metric. Voted rows and {@code CATCHUP_EXPIRED} rows
 * (correctly unvoted replays) are excluded from the miss blocks.
 */
final class VoteMissReportTest {

  private static final String HEADER =
      "ts_iso,announce_slot,rb_hash,eb_hash,seen_slot,in_window,closure_path,closure_at_slot,"
          + "votable,voted,seats_signed,miss_reason,detail";

  private static final String RB_VOTED = "aa".repeat(32);
  private static final String RB_CATCHUP = "bb".repeat(32);
  private static final String RB_MISS = "cc".repeat(32);
  private static final String EB_MISS = "dd".repeat(32);

  private static List<String> ledger() {
    return List.of(
        HEADER,
        "2026-07-18T00:00:00Z,100," + RB_VOTED + "," + "ee".repeat(32)
            + ",100,true,OFFER,103,true,true,2,,",
        "2026-07-18T00:01:00Z,200," + RB_CATCHUP + "," + "ff".repeat(32)
            + ",500,false,NONE,,false,false,0,CATCHUP_EXPIRED,",
        "2026-07-18T00:02:00Z,300," + RB_MISS + "," + EB_MISS
            + ",300,true,LADDER_4,308,true,false,0,TOO_LATE_CLOSURE,svc=no-closure");
  }

  @Test
  void printsEachNonCatchupMissWithItsFullContext() {
    String report = VoteMissReport.report(ledger());
    assertTrue(report.contains(RB_MISS), "the real miss is listed: " + report);
    assertTrue(report.contains("TOO_LATE_CLOSURE"), report);
    assertTrue(report.contains("LADDER_4"), "the closure acquisition path is RCA context");
    assertTrue(report.contains("308"), "the closure arrival slot is RCA context");
    assertTrue(report.contains("svc=no-closure"), "the service gate detail is RCA context");
    assertTrue(report.contains(EB_MISS), "the announced EB hash is RCA context");
  }

  @Test
  void excludesVotedAndCatchupRowsFromTheMissBlocks() {
    String report = VoteMissReport.report(ledger());
    assertFalse(report.contains(RB_VOTED), "a voted row is not a miss");
    assertFalse(report.contains(RB_CATCHUP), "catch-up rows were never actionable");
  }

  @Test
  void summarizesTheHeadlineMetric() {
    String report = VoteMissReport.report(ledger());
    // votable = the voted row + the real miss (catch-up is excluded from the denominator).
    assertTrue(report.contains("votable=2"), report);
    assertTrue(report.contains("voted=1"), report);
  }

  @Test
  void emptyLedgerReportsNoMisses() {
    String report = VoteMissReport.report(List.of(HEADER));
    assertTrue(report.contains("no misses"), report);
  }

  private static final String RB_MOVED = "11".repeat(32);
  private static final String RB_PHANTOM = "22".repeat(32);
  private static final String RB_GAP = "33".repeat(32);

  @Test
  void chainMovedPastRowsAreStructuralNotActionable() {
    // CHAIN_MOVED_PAST is the spec's ChainTipDoesNotAnnounce non-vote (LeiosVoting.hs) —
    // excluded from the actionable miss blocks, surfaced only as a structural count.
    String report =
        VoteMissReport.report(
            List.of(
                HEADER,
                "2026-07-20T00:00:00Z,100," + RB_MOVED + "," + "44".repeat(32)
                    + ",100,true,OFFER,103,false,false,0,CHAIN_MOVED_PAST,svc=tip-not-announcer"));
    assertFalse(report.contains(RB_MOVED), "a spec non-vote is not an actionable miss: " + report);
    assertTrue(report.contains("no misses"), report);
    assertTrue(report.contains("moved-past=1"), "structural section counts it: " + report);
  }

  @Test
  void unknownRbRowReconciledByALaterSameRbRowIsNotActionable() {
    // A pre-grace-fix ledger can hold phantom UNKNOWN_RB rows (the peer vote raced our
    // announcement observation); a LATER row for the SAME rb proves the announce was seen —
    // reconcile it out of the actionable list.
    String report =
        VoteMissReport.report(
            List.of(
                HEADER,
                "2026-07-20T00:00:00Z,," + RB_PHANTOM
                    + ",,200,false,NONE,,false,false,0,UNKNOWN_RB,peer vote for RB never seen"
                    + " announced (follow gap)",
                "2026-07-20T00:00:30Z,199," + RB_PHANTOM + "," + "55".repeat(32)
                    + ",201,true,OFFER,203,true,true,1,,vote-preceded-announce"));
    assertFalse(
        report.contains("UNKNOWN_RB"),
        "the phantom is reconciled against the later same-rb row: " + report);
    assertTrue(report.contains("unknown-rb-reconciled=1"), report);
    assertTrue(report.contains("no misses"), report);
  }

  @Test
  void genuineUnknownRbRowStaysActionable() {
    String report =
        VoteMissReport.report(
            List.of(
                HEADER,
                "2026-07-20T00:00:00Z,," + RB_GAP
                    + ",,300,false,NONE,,false,false,0,UNKNOWN_RB,peer vote for RB never seen"
                    + " announced (follow gap)"));
    assertTrue(report.contains(RB_GAP), "a real follow gap keeps its RCA block: " + report);
    assertTrue(report.contains("UNKNOWN_RB"), report);
  }
}
