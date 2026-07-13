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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.AuthoritativeVerdictCsv.Verdict;
import com.zw3rk.bean.node.forge.ForgeAdoptionAuthoritative.SettlePredicate;
import com.zw3rk.bean.node.forge.ForgeMetricsCsv.ForgedBlock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * TDD for {@link ForgeAdoptionAuthoritative#refresh} — the oracle-join. The load-bearing
 * behaviours: idempotency (terminal verdicts reused, no oracle call), the settle window (recent
 * blocks not queried, emitted pending), re-query of prior UNKNOWN, fail-soft pass-through, and
 * throttling only on real oracle hits.
 */
final class ForgeAdoptionAuthoritativeTest {

  private static final String H1 =
      "aaaa000000000000000000000000000000000000000000000000000000000001";
  private static final String H2 =
      "bbbb000000000000000000000000000000000000000000000000000000000002";
  private static final String H3 =
      "cccc000000000000000000000000000000000000000000000000000000000003";

  private static final SettlePredicate ALL_SETTLED = slot -> true;
  private static final Runnable NO_THROTTLE = () -> {};
  // FORGE-2: the two-strike ORPHANED-confirm gap. These unit tests exercise a single run each (no
  // provisional-orphan prior), so the gap value is immaterial to their assertions.
  private static final Duration GAP = Duration.ofMinutes(10);

  /** A map-backed oracle that counts calls and records which hashes it was asked about. */
  private static final class MapOracle implements ForgeAdoptionOracle {
    final Map<String, AdoptionStatus> byHash;
    final AtomicInteger calls = new AtomicInteger();
    final List<String> queried = new ArrayList<>();

    MapOracle(Map<String, AdoptionStatus> byHash) {
      this.byHash = byHash;
    }

    @Override
    public AdoptionStatus verdict(long blockNo, String forgedHashHex) {
      calls.incrementAndGet();
      String h = forgedHashHex.trim().toLowerCase(Locale.ROOT);
      queried.add(h);
      return byHash.getOrDefault(h, AdoptionStatus.UNKNOWN);
    }
  }

  private static ForgedBlock blk(long block, String hash, long slot) {
    return new ForgedBlock(block, hash, slot);
  }

  @Test
  void queriesSettledBlocksAndStampsCheckedAt() {
    MapOracle oracle =
        new MapOracle(Map.of(H1, AdoptionStatus.ADOPTED, H2, AdoptionStatus.ORPHANED));
    AtomicInteger throttles = new AtomicInteger();
    List<Verdict> v =
        ForgeAdoptionAuthoritative.refresh(
            List.of(blk(5000, H1, 100), blk(5001, H2, 120)),
            Map.of(),
            ALL_SETTLED,
            oracle,
            () -> "2026-07-06T00:00:00Z",
            throttles::incrementAndGet,
            GAP);
    assertEquals(2, v.size());
    assertEquals(AdoptionStatus.ADOPTED, v.get(0).status());
    // FORGE-2 (task #196): a single empty (ORPHANED) oracle answer is PROVISIONAL, not a terminal
    // ORPHANED — Koios indexer lag manifests as an empty result. It is surfaced as pending
    // (UNKNOWN)
    // with the first-orphan-sighting recorded in checked_at, and re-queried next run; only a
    // confirming second empty answer a gap later makes it terminal (see
    // Regression_forge2_koios_orphan_lag_two_strike). ADOPTED stays first-sight-terminal.
    assertEquals(AdoptionStatus.UNKNOWN, v.get(1).status(), "first ORPHANED answer is provisional");
    assertTrue(
        v.get(1).checkedAt().startsWith("orphan-since:"),
        "provisional orphan records its first sighting: " + v.get(1).checkedAt());
    assertEquals("2026-07-06T00:00:00Z", v.get(0).checkedAt());
    assertEquals(2, oracle.calls.get(), "both settled, undecided blocks queried");
    assertEquals(2, throttles.get(), "throttle called once per oracle hit");
  }

  @Test
  void reusesPriorTerminalVerdictsWithoutQuerying() {
    // H1 already ADOPTED, H2 already ORPHANED on a prior run — neither is re-queried (idempotent).
    MapOracle oracle = new MapOracle(Map.of(H3, AdoptionStatus.ADOPTED));
    Map<String, Verdict> prior =
        Map.of(
            H1, new Verdict(5000, H1, AdoptionStatus.ADOPTED, "2026-07-01T00:00:00Z"),
            H2, new Verdict(5001, H2, AdoptionStatus.ORPHANED, "2026-07-01T00:00:00Z"));
    List<Verdict> v =
        ForgeAdoptionAuthoritative.refresh(
            List.of(blk(5000, H1, 100), blk(5001, H2, 120), blk(5002, H3, 140)),
            prior,
            ALL_SETTLED,
            oracle,
            () -> "2026-07-06T00:00:00Z",
            NO_THROTTLE,
            GAP);
    assertEquals(3, v.size());
    assertEquals(AdoptionStatus.ADOPTED, v.get(0).status());
    assertEquals("2026-07-01T00:00:00Z", v.get(0).checkedAt(), "terminal verdict reused verbatim");
    assertEquals(1, oracle.calls.get(), "only the new block H3 hit the oracle");
    assertTrue(oracle.queried.contains(H3));
    assertFalse(oracle.queried.contains(H1));
  }

  @Test
  void doesNotQueryBlocksInsideTheSettleWindow() {
    // now=200, settle floor=100: a block at slot 150 is too recent → pending, not queried (no false
    // ORPHANED on a not-yet-indexed hash); a block at slot 90 is settled → queried.
    MapOracle oracle = new MapOracle(Map.of(H1, AdoptionStatus.ADOPTED));
    SettlePredicate settled = slot -> slot <= 100;
    List<Verdict> v =
        ForgeAdoptionAuthoritative.refresh(
            List.of(blk(5000, H1, 90), blk(5001, H2, 150)),
            Map.of(),
            settled,
            oracle,
            () -> "2026-07-06T00:00:00Z",
            NO_THROTTLE,
            GAP);
    assertEquals(AdoptionStatus.ADOPTED, v.get(0).status());
    assertEquals(AdoptionStatus.UNKNOWN, v.get(1).status(), "unsettled block is pending");
    assertEquals("", v.get(1).checkedAt(), "pending block has a blank checked_at (never queried)");
    assertEquals(1, oracle.calls.get(), "only the settled block hit the oracle");
    assertFalse(oracle.queried.contains(H2));
  }

  @Test
  void reQueriesPriorUnknownOnceSettled() {
    // A prior UNKNOWN is NOT terminal — it must be re-asked (Koios may have been down / too
    // recent).
    MapOracle oracle = new MapOracle(Map.of(H1, AdoptionStatus.ADOPTED));
    Map<String, Verdict> prior = Map.of(H1, new Verdict(5000, H1, AdoptionStatus.UNKNOWN, ""));
    List<Verdict> v =
        ForgeAdoptionAuthoritative.refresh(
            List.of(blk(5000, H1, 100)),
            prior,
            ALL_SETTLED,
            oracle,
            () -> "2026-07-06T00:00:00Z",
            NO_THROTTLE,
            GAP);
    assertEquals(
        AdoptionStatus.ADOPTED, v.get(0).status(), "prior UNKNOWN re-queried, now decided");
    assertEquals(1, oracle.calls.get());
  }

  @Test
  void oracleUnknownIsPassedThroughButStamped() {
    // A settled block the oracle cannot decide (fail-soft UNKNOWN) is stamped as checked, and it is
    // NOT a false ORPHANED. It stays re-queryable next run (prior-UNKNOWN path above).
    MapOracle oracle = new MapOracle(Map.of()); // everything UNKNOWN
    List<Verdict> v =
        ForgeAdoptionAuthoritative.refresh(
            List.of(blk(5000, H1, 100)),
            Map.of(),
            ALL_SETTLED,
            oracle,
            () -> "2026-07-06T00:00:00Z",
            NO_THROTTLE,
            GAP);
    assertEquals(AdoptionStatus.UNKNOWN, v.get(0).status());
    assertEquals("2026-07-06T00:00:00Z", v.get(0).checkedAt(), "queried, so stamped");
    assertEquals(1, oracle.calls.get());
  }

  @Test
  void inputOrderIsPreserved() {
    MapOracle oracle =
        new MapOracle(
            Map.of(
                H1,
                AdoptionStatus.ADOPTED,
                H2,
                AdoptionStatus.ADOPTED,
                H3,
                AdoptionStatus.ORPHANED));
    List<Verdict> v =
        ForgeAdoptionAuthoritative.refresh(
            List.of(blk(5002, H3, 140), blk(5000, H1, 100), blk(5001, H2, 120)),
            Map.of(),
            ALL_SETTLED,
            oracle,
            () -> "t",
            NO_THROTTLE,
            GAP);
    assertEquals(List.of(5002L, 5000L, 5001L), v.stream().map(Verdict::blockNo).toList());
  }
}
