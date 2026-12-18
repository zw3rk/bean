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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.demo.ClosureFetchOutcome;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSource;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The closure-fetch journal makes the fetch <b>self-diagnosing</b> (2026-08-30T00:28Z incident):
 * every dial is recorded with its source, outcome and elapsed ms, each distinguishable outcome
 * produces a distinguishable per-attempt record, and the concession line can then summarize the
 * whole campaign instead of reporting a bare attempt count. Both the log volume and the memory are
 * BOUNDED — this feeds the live fold path of a 1-second-slot producer.
 */
final class LeiosClosureFetchJournalTest {

  private static final LeiosClosureSource A = new LeiosClosureSource("a.example", 3001, 164);
  private static final LeiosClosureSource B = new LeiosClosureSource("b.example", 3001, 164);

  private static byte[] ebHash(int seed) {
    byte[] h = new byte[32];
    java.util.Arrays.fill(h, (byte) seed);
    return h;
  }

  private record Line(System.Logger.Level level, String text) {}

  private static final class Collector {
    final List<Line> lines = new ArrayList<>();

    LeiosClosureFetchJournal journal() {
      return new LeiosClosureFetchJournal((level, text) -> lines.add(new Line(level, text)));
    }
  }

  @Test
  @DisplayName("(+) every distinguishable outcome produces a distinguishable per-attempt record")
  void eachOutcomeProducesItsDistinguishableRecord() {
    Collector out = new Collector();
    LeiosClosureFetchJournal journal = out.journal();
    byte[] eb = ebHash(0x0E);
    DemoPoint point = new DemoPoint(1581003, eb);

    for (ClosureFetchOutcome outcome : ClosureFetchOutcome.values()) {
      journal.attempted(A, point, outcome, 42);
      Line line = out.lines.get(out.lines.size() - 1);
      assertTrue(
          line.text().contains(outcome.name()),
          "the attempt line names the outcome: " + line.text());
      assertTrue(
          line.text().contains(outcome.detail()),
          "the attempt line explains the outcome: " + line.text());
      assertTrue(
          line.text().contains("a.example:3001:164"),
          "the attempt line names the dialled source: " + line.text());
      assertTrue(line.text().contains("42 ms"), "the attempt line has elapsed ms: " + line.text());
      assertTrue(
          line.text().contains("announce slot 1581003"),
          "the attempt line names the EB's announce slot: " + line.text());
      assertEquals(
          outcome.held() ? System.Logger.Level.INFO : System.Logger.Level.WARNING,
          line.level(),
          "misses are WARNING, successes INFO: " + line.text());
    }
  }

  @Test
  @DisplayName("(-) with no offer graph every dial is stamped UNOFFERED — which is the truth")
  void withoutTheOfferGraphEveryDialIsBlind() {
    Collector out = new Collector();
    LeiosClosureFetchJournal journal = out.journal();

    journal.attempted(A, new DemoPoint(1581003, ebHash(1)), ClosureFetchOutcome.EB_ABSENT, 92);

    assertTrue(out.lines.getFirst().text().contains("dial=UNOFFERED"), out.lines.getFirst().text());
  }

  @Test
  @DisplayName(
      "(+) THE SPLIT: an offered dial and an un-offered dial are distinguishable in the record")
  void offeredAndBlindDialsAreDistinguishable() {
    // Without this the two policies pool into one EB_ABSENT rate and the whole offer graph is
    // unfalsifiable: its acceptance predicate is that EB_ABSENT collapses on OFFERED dials while
    // surviving on UNOFFERED ones.
    Collector out = new Collector();
    LeiosClosureFetchJournal journal = out.journal();
    DemoPoint point = new DemoPoint(1581003, ebHash(1));
    journal.setOfferProvenance((p, source) -> source.equals(A));

    journal.attempted(A, point, ClosureFetchOutcome.SERVED, 120);
    journal.attempted(B, point, ClosureFetchOutcome.EB_ABSENT, 92);

    assertTrue(out.lines.get(0).text().contains("dial=OFFERED"), out.lines.get(0).text());
    assertTrue(out.lines.get(1).text().contains("dial=UNOFFERED"), out.lines.get(1).text());
  }

  @Test
  @DisplayName("(-) a throwing provenance predicate must never cost the fold")
  void aThrowingProvenanceIsContained() {
    Collector out = new Collector();
    LeiosClosureFetchJournal journal = out.journal();
    journal.setOfferProvenance(
        (p, source) -> {
          throw new IllegalStateException("observability must never cost the fold");
        });

    journal.attempted(A, new DemoPoint(1, ebHash(1)), ClosureFetchOutcome.EB_ABSENT, 1);

    assertTrue(out.lines.getFirst().text().contains("dial=UNOFFERED"), out.lines.getFirst().text());
  }

  @Test
  @DisplayName("(+) the concession summary aggregates per source AND outcome, with counts")
  void summarizeAggregatesPerSourceAndOutcome() {
    LeiosClosureFetchJournal journal = new Collector().journal();
    byte[] eb = ebHash(0x0E);
    DemoPoint point = new DemoPoint(1581003, eb);

    // Three budgeted rounds against two sources: the incident shape (primary silent, extra dead).
    for (int round = 0; round < 3; round++) {
      journal.attempted(A, point, ClosureFetchOutcome.NO_EB_REPLY, 10_000 + round);
      journal.attempted(B, point, ClosureFetchOutcome.CONNECT_FAILED, 20 + round);
    }

    String summary = journal.summarize(1581003, eb);
    assertTrue(summary.contains("6 dial(s)"), summary);
    assertTrue(summary.contains("2 source(s)"), summary);
    assertTrue(summary.contains("a.example:3001:164 → NO_EB_REPLY ×3"), summary);
    assertTrue(summary.contains("b.example:3001:164 → CONNECT_FAILED ×3"), summary);
    assertTrue(summary.contains("last 10002 ms"), summary);
    assertTrue(summary.contains("last 22 ms"), summary);
  }

  @Test
  @DisplayName("(-) an EB never dialled summarizes to empty — the caller keeps its fallback text")
  void unknownEbSummarizesEmpty() {
    LeiosClosureFetchJournal journal = new Collector().journal();
    assertEquals("", journal.summarize(999, ebHash(1)));
  }

  @Test
  @DisplayName("(+) two EBs at one announce slot never share a campaign (P1 identity)")
  void distinctEbsAtOneSlotStaySeparate() {
    LeiosClosureFetchJournal journal = new Collector().journal();
    byte[] eb1 = ebHash(1);
    byte[] eb2 = ebHash(2);
    journal.attempted(A, new DemoPoint(500, eb1), ClosureFetchOutcome.CONNECT_FAILED, 5);
    journal.attempted(A, new DemoPoint(500, eb2), ClosureFetchOutcome.NO_EB_REPLY, 7);

    assertTrue(journal.summarize(500, eb1).contains("CONNECT_FAILED"));
    assertTrue(journal.summarize(500, eb2).contains("NO_EB_REPLY"));
    assertTrue(!journal.summarize(500, eb1).contains("NO_EB_REPLY"));
  }

  @Test
  @DisplayName("(-) per-EB attempt LINES are capped; recording continues silently (bounded log)")
  void perEbLogLinesAreBounded() {
    Collector out = new Collector();
    LeiosClosureFetchJournal journal = out.journal();
    byte[] eb = ebHash(0x0E);
    DemoPoint point = new DemoPoint(1581003, eb);

    int attempts = LeiosClosureFetchJournal.MAX_LOGGED_ATTEMPTS_PER_EB + 8;
    for (int i = 0; i < attempts; i++) {
      journal.attempted(A, point, ClosureFetchOutcome.CONNECT_FAILED, 10);
    }

    // Cap lines + exactly one suppression notice — a stall/repair campaign cannot flood the log.
    assertEquals(LeiosClosureFetchJournal.MAX_LOGGED_ATTEMPTS_PER_EB + 1, out.lines.size());
    assertTrue(
        out.lines.get(out.lines.size() - 1).text().contains("not logged individually"),
        "the last line says recording continues silently");
    // ...but the RECORD kept counting every dial.
    assertTrue(journal.summarize(1581003, eb).contains(attempts + " dial(s)"));
  }

  @Test
  @DisplayName("(-) campaigns are LRU-bounded — a long run cannot grow the journal without limit")
  void campaignsAreBounded() {
    LeiosClosureFetchJournal journal = new Collector().journal();
    byte[] first = ebHash(0);
    journal.attempted(A, new DemoPoint(1, first), ClosureFetchOutcome.CONNECT_FAILED, 1);
    for (int i = 1; i <= LeiosClosureFetchJournal.MAX_CAMPAIGNS; i++) {
      journal.attempted(A, new DemoPoint(1 + i, ebHash(i)), ClosureFetchOutcome.NO_EB_REPLY, 1);
    }

    assertEquals("", journal.summarize(1, first), "the eldest campaign was evicted");
    assertTrue(
        journal
            .summarize(1 + LeiosClosureFetchJournal.MAX_CAMPAIGNS, ebHash(16))
            .contains("1 dial(s)"),
        "the newest campaign is retained");
  }

  @Test
  @DisplayName("(-) a throwing line sink never escapes into the fold path")
  void throwingSinkIsContained() {
    LeiosClosureFetchJournal journal =
        new LeiosClosureFetchJournal(
            (level, text) -> {
              throw new IllegalStateException("logging backend down");
            });
    org.junit.jupiter.api.Assertions.assertDoesNotThrow(
        () ->
            journal.attempted(
                A, new DemoPoint(7, ebHash(7)), ClosureFetchOutcome.CONNECT_FAILED, 3));
    assertTrue(journal.summarize(7, ebHash(7)).contains("1 dial(s)"), "still recorded");
  }
}
