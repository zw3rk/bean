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
package com.zw3rk.bean.node.forge.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.node.forge.AdoptionStatus;
import com.zw3rk.bean.node.forge.AuthoritativeVerdictCsv;
import com.zw3rk.bean.node.forge.AuthoritativeVerdictCsv.Verdict;
import com.zw3rk.bean.node.forge.ForgeAdoptionAuthoritative;
import com.zw3rk.bean.node.forge.ForgeAdoptionAuthoritative.SettlePredicate;
import com.zw3rk.bean.node.forge.ForgeAdoptionOracle;
import com.zw3rk.bean.node.forge.ForgeAdoptionOracle.Response;
import com.zw3rk.bean.node.forge.ForgeAdoptionOracle.Transport;
import com.zw3rk.bean.node.forge.ForgeMetricsCsv.ForgedBlock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>FORGE-2</b> (task #196): the authoritative Koios oracle must survive indexer
 * lag before it records a block terminally ORPHANED.
 *
 * <p><b>The defect.</b> {@code KoiosAdoptionOracle.interpret} maps a well-formed empty {@code []}
 * to ORPHANED, and {@code ForgeAdoptionAuthoritative.refresh} treated any prior non-UNKNOWN verdict
 * as <em>terminal</em> ("a settled block's fate never changes"). The only guard was the ~120-slot
 * (~2 min) settle window — inside Koios's own indexing lag. So a genuinely ADOPTED block whose hash
 * Koios had simply not indexed yet got one empty answer and was recorded ORPHANED <em>forever</em>,
 * under-reporting the exact win rate the report calls ground truth.
 *
 * <p><b>The fix (this pins it).</b> ADOPTED stays first-sight-terminal (a found-on-chain hash is
 * authoritative immediately), but ORPHANED is no longer terminal on the first empty answer:
 *
 * <ul>
 *   <li>(c) a single {@code []} is <em>provisional</em> — surfaced as pending (UNKNOWN), re-queried
 *       next run — never a terminal ORPHANED;
 *   <li>(a) an ADOPTED answer arriving after a provisional {@code []} (Koios caught up) wins — the
 *       block is ADOPTED, not locked to a false ORPHANED;
 *   <li>(b) only a <em>second</em> {@code []} at least the confirm-gap later promotes it to
 *       terminal ORPHANED (and it is then genuinely terminal, immune to a later flap).
 * </ul>
 *
 * <p>The scenario drives the <b>real</b> {@link
 * com.zw3rk.bean.node.forge.KoiosAdoptionOracle} (via {@link ForgeAdoptionOracle#forNetwork})
 * with a scripted Koios body per run, and the real {@link ForgeAdoptionAuthoritative#refresh}
 * across runs — persisting the between-run state through the actual {@link AuthoritativeVerdictCsv}
 * round-trip, so the provisional-orphan memory is proven CSV-compatible (the offline #152 pipeline
 * dedupes by hash and reads status ∈ ADOPTED|ORPHANED|UNKNOWN — a provisional orphan reads back as
 * pending, exactly right).
 */
final class Regression_forge2_koios_orphan_lag_two_strike {

  private static final String H =
      "abc0000000000000000000000000000000000000000000000000000000000def";

  // Settled by slot: the settle window is not what this test exercises — it exercises the SECOND
  // guard (two-strike). Every block here is old enough to be queried.
  private static final SettlePredicate SETTLED = slot -> true;
  private static final Runnable NO_THROTTLE = () -> {};
  private static final Duration GAP = Duration.ofMinutes(10);

  // Wall-clock stamps for the successive runs (the confirm-gap is measured against these).
  private static final String T0 = "2026-07-06T00:00:00Z";
  private static final String T0_PLUS_5M = "2026-07-06T00:05:00Z"; // inside the 10 min gap
  private static final String T0_PLUS_11M = "2026-07-06T00:11:00Z"; // past the 10 min gap
  private static final String T0_PLUS_20M = "2026-07-06T00:20:00Z";

  /** Koios "empty result" — the well-formed 200 that says "I do not (yet) have this block". */
  private static final Response EMPTY = new Response(200, "[]");

  /** Koios "found it" — a matched block object carrying a block_height ⇒ ADOPTED. */
  private static final Response FOUND =
      new Response(200, "[{\"hash\":\"" + H + "\",\"block_height\":123}]");

  private static ForgeAdoptionOracle koios(Response canned) {
    Transport t = request -> canned;
    return ForgeAdoptionOracle.forNetwork("preprod", t);
  }

  private static ForgedBlock block() {
    return new ForgedBlock(5000L, H, 100L);
  }

  /**
   * One generator run: refresh the single forged block against {@code canned}, stamped {@code at}.
   */
  private static Verdict run(Response canned, Map<String, Verdict> prior, String at) {
    List<Verdict> out =
        ForgeAdoptionAuthoritative.refresh(
            List.of(block()), prior, SETTLED, koios(canned), () -> at, NO_THROTTLE, GAP);
    return out.get(0);
  }

  /**
   * Persist a run's verdicts and read them back as the next run's prior <b>through the real CSV
   * codec</b> — proving the provisional-orphan state survives serialization within the frozen
   * {@code block_no,hash,status,checked_at} schema.
   */
  private static Map<String, Verdict> asPriorViaCsv(Verdict v) {
    String csv = AuthoritativeVerdictCsv.render(List.of(v));
    return AuthoritativeVerdictCsv.parseByHash(List.of(csv.split("\n", -1)));
  }

  // (c) A single [] is NOT yet terminal — it is provisional (pending), never a locked ORPHANED.
  @Test
  void singleEmptyAnswerIsProvisionalNotTerminalOrphaned() {
    Verdict v = run(EMPTY, Map.of(), T0);
    assertNotEquals(
        AdoptionStatus.ORPHANED,
        v.status(),
        "a single empty Koios answer must NOT lock a terminal ORPHANED (indexer lag)");
    assertEquals(
        AdoptionStatus.UNKNOWN,
        v.status(),
        "first empty answer is provisional/pending, re-queried");
  }

  // (a) [] then ADOPTED within the window ⇒ ADOPTED — the lagged block, once indexed, is not lost.
  @Test
  void emptyThenAdoptedWithinWindowIsAdoptedNotLockedOrphaned() {
    Verdict first = run(EMPTY, Map.of(), T0);
    assertEquals(AdoptionStatus.UNKNOWN, first.status(), "first [] is provisional");

    Verdict second = run(FOUND, asPriorViaCsv(first), T0_PLUS_5M);
    assertEquals(
        AdoptionStatus.ADOPTED,
        second.status(),
        "Koios caught up (ADOPTED) — the block wins, it was never a real orphan");
  }

  // (b) Two [] at least the gap apart ⇒ terminal ORPHANED, and then genuinely terminal.
  @Test
  void twoEmptyAnswersAtLeastGapApartConfirmTerminalOrphaned() {
    Verdict first = run(EMPTY, Map.of(), T0);
    assertEquals(AdoptionStatus.UNKNOWN, first.status(), "first [] is provisional, not terminal");

    Verdict second = run(EMPTY, asPriorViaCsv(first), T0_PLUS_11M);
    assertEquals(
        AdoptionStatus.ORPHANED,
        second.status(),
        "a second [] past the confirm-gap promotes to terminal ORPHANED");

    // Now genuinely terminal: even a later ADOPTED flap does not un-orphan a confirmed orphan.
    Verdict third = run(FOUND, asPriorViaCsv(second), T0_PLUS_20M);
    assertEquals(
        AdoptionStatus.ORPHANED, third.status(), "a confirmed ORPHANED is terminal and reused");
  }

  // (b′) A second [] still INSIDE the gap stays provisional — the gap is real, not a mere re-ask.
  @Test
  void secondEmptyAnswerInsideGapStaysProvisional() {
    Verdict first = run(EMPTY, Map.of(), T0);
    Verdict second = run(EMPTY, asPriorViaCsv(first), T0_PLUS_5M);
    assertEquals(
        AdoptionStatus.UNKNOWN,
        second.status(),
        "two [] closer than the confirm-gap must NOT yet confirm ORPHANED");
  }
}
