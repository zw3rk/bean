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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.node.forge.AuthoritativeVerdictCsv.Verdict;
import com.zw3rk.bean.node.forge.ForgeAdoptionAuthoritative.SettlePredicate;
import com.zw3rk.bean.node.forge.ForgeMetricsCsv.ForgedBlock;
import com.zw3rk.bean.node.forge.SentryChainWindowClient.Transport;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * TDD for {@link SentryAdoptionOracle} — the sentry-fleet-backed SHADOW implementation of {@link
 * ForgeAdoptionOracle} (Phase 3 consumer C). All fixtures are HAND-CRAFTED (deterministic, no
 * network dependency), a linear 10-block chain (heights 100..109, settleDepth 3, so the tip 109 is
 * settled down to height 106) with two deliberately-injected off-spine siblings — one settled
 * (105), one not yet (108) — to exercise every branch of the verdict rule.
 *
 * <p>The load-bearing invariant, mirroring {@link ForgeAdoptionOracleTest}, is <b>fail-soft</b>: no
 * ambiguous input (absent hash, unsettled hash, or an off-spine hash with no settled spine sibling
 * at its height) may ever produce a spurious {@link AdoptionStatus#ORPHANED}.
 */
final class SentryAdoptionOracleTest {

  // -----------------------------------------------------------------------------------------
  // Fixture: a linear spine h100..h109 (each the previous block's successor), settleDepth=3,
  // plus two off-spine siblings: h105b (settled: 109-105=4>=3) and h108b (NOT settled:
  // 109-108=1<3).
  // -----------------------------------------------------------------------------------------

  private static String blockJson(String hash, String prevHash, long slot, long blockNo) {
    return "{\"block_hash\":\""
        + hash
        + "\",\"prev_hash\":\""
        + prevHash
        + "\",\"slot_no\":\""
        + slot
        + "\",\"block_no\":\""
        + blockNo
        + "\",\"pool_id\":\"pool1\",\"first_seen_ns\":\"0\",\"sensors\":1,\"body_size\":0,"
        + "\"ticker\":\"\",\"pool_name\":\"\"}";
  }

  private static String chainJson(String network, int settleDepth, String... blockJsons) {
    return "{\"network\":\""
        + network
        + "\",\"settle_depth\":"
        + settleDepth
        + ",\"blocks\":["
        + String.join(",", blockJsons)
        + "],\"forks\":[]}";
  }

  private static final String FIXTURE =
      chainJson(
          "preview",
          3,
          // The linear canonical spine, heights 100..109.
          blockJson("h100", "genesis", 1000, 100),
          blockJson("h101", "h100", 1001, 101),
          blockJson("h102", "h101", 1002, 102),
          blockJson("h103", "h102", 1003, 103),
          blockJson("h104", "h103", 1004, 104),
          blockJson("h105", "h104", 1005, 105),
          blockJson("h106", "h105", 1006, 106),
          blockJson("h107", "h106", 1007, 107),
          blockJson("h108", "h107", 1008, 108),
          blockJson("h109", "h108", 1009, 109), // best tip: highest blockNo
          // Off-spine sibling at height 105 — SETTLED (109-105=4>=3): a genuine confirmed orphan.
          blockJson("h105b", "h104", 1005, 105),
          // Off-spine sibling at height 108 — NOT settled (109-108=1<3): still provisional.
          blockJson("h108b", "h107", 1008, 108));

  /** A canned transport that returns one fixed body and counts how many times it was hit. */
  private static final class CannedTransport implements Transport {
    private final String body;
    final AtomicInteger calls = new AtomicInteger();

    CannedTransport(String body) {
      this.body = body;
    }

    @Override
    public String get(URI uri, Map<String, String> headers) {
      calls.incrementAndGet();
      return body;
    }
  }

  private static final class FailingTransport implements Transport {
    final AtomicInteger calls = new AtomicInteger();

    @Override
    public String get(URI uri, Map<String, String> headers) throws IOException {
      calls.incrementAndGet();
      throw new IOException("sentry-api unreachable");
    }
  }

  private static SentryAdoptionOracle oracleOverFixture() {
    SentryChainWindowClient client =
        new SentryChainWindowClient(
            "https://sentry-api.kalxas.com", "Basic x", new CannedTransport(FIXTURE));
    return new SentryAdoptionOracle("preview", client, 30);
  }

  // ---------------------------------------------------------------------------------------------
  // ADOPTED: a settled hash on the canonical spine.
  // ---------------------------------------------------------------------------------------------

  @Test
  void settledSpineHashIsAdopted() {
    SentryAdoptionOracle oracle = oracleOverFixture();
    assertEquals(AdoptionStatus.ADOPTED, oracle.verdict(104, "h104"));
  }

  @Test
  void hashCaseIsNormalizedBeforeLookup() {
    // Upper-case input must still match the lower-hex spine entry.
    SentryAdoptionOracle oracle = oracleOverFixture();
    assertEquals(AdoptionStatus.ADOPTED, oracle.verdict(104, "H104"));
  }

  // ---------------------------------------------------------------------------------------------
  // ORPHANED: an off-spine hash whose height has a settled spine sibling.
  // ---------------------------------------------------------------------------------------------

  @Test
  void settledOffSpineHashWithASpineSiblingIsOrphaned() {
    SentryAdoptionOracle oracle = oracleOverFixture();
    assertEquals(AdoptionStatus.ORPHANED, oracle.verdict(105, "h105b"));
    // The spine's own block at that height is still ADOPTED — the sibling relationship is
    // asymmetric by hash, not by height.
    assertEquals(AdoptionStatus.ADOPTED, oracle.verdict(105, "h105"));
  }

  // ---------------------------------------------------------------------------------------------
  // UNKNOWN (pending): a spine hash too close to the tip to be settled.
  // ---------------------------------------------------------------------------------------------

  @Test
  void spineHashTooCloseToTipIsPendingNotAdopted() {
    // bestBlockNo=109, settleDepth=3: height 108 is only 1 deep — not settled yet.
    SentryAdoptionOracle oracle = oracleOverFixture();
    assertEquals(AdoptionStatus.UNKNOWN, oracle.verdict(108, "h108"));
  }

  @Test
  void offSpineHashWithAnUnsettledSpineSiblingStaysUnknownNotOrphaned() {
    // h108b is off-spine at height 108, whose spine sibling h108 exists but is NOT settled yet —
    // must NOT be reported ORPHANED (that would be a false orphan on a still-live race).
    SentryAdoptionOracle oracle = oracleOverFixture();
    assertEquals(AdoptionStatus.UNKNOWN, oracle.verdict(108, "h108b"));
  }

  // ---------------------------------------------------------------------------------------------
  // UNKNOWN (absent): a hash never observed in the fetch window.
  // ---------------------------------------------------------------------------------------------

  @Test
  void hashAbsentFromTheWindowIsUnknownNeverOrphaned() {
    SentryAdoptionOracle oracle = oracleOverFixture();
    assertEquals(AdoptionStatus.UNKNOWN, oracle.verdict(4_000_000, "never-seen-this-hash"));
  }

  @Test
  void nullOrBlankHashIsUnknown() {
    SentryAdoptionOracle oracle = oracleOverFixture();
    assertEquals(AdoptionStatus.UNKNOWN, oracle.verdict(104, null));
    assertEquals(AdoptionStatus.UNKNOWN, oracle.verdict(104, "   "));
  }

  // ---------------------------------------------------------------------------------------------
  // UNKNOWN (dead oracle): the one fetch throws — every subsequent verdict() fails soft.
  // ---------------------------------------------------------------------------------------------

  @Test
  void deadTransportMakesEveryVerdictUnknown() {
    SentryChainWindowClient client =
        new SentryChainWindowClient(
            "https://sentry-api.kalxas.com", "Basic x", new FailingTransport());
    SentryAdoptionOracle oracle = new SentryAdoptionOracle("preview", client, 30);

    // Even a hash that WOULD be ADOPTED on a live fetch must fail soft when the fetch itself fails.
    assertEquals(AdoptionStatus.UNKNOWN, oracle.verdict(104, "h104"));
    assertEquals(AdoptionStatus.UNKNOWN, oracle.verdict(105, "h105b"));
    assertEquals(AdoptionStatus.UNKNOWN, oracle.verdict(999, "anything"));
  }

  // ---------------------------------------------------------------------------------------------
  // Single fetch: /v1/chain is hit exactly once, no matter how many verdict() calls follow.
  // ---------------------------------------------------------------------------------------------

  @Test
  void fetchesTheWindowOnceAndCachesItAcrossManyVerdictCalls() {
    CannedTransport transport = new CannedTransport(FIXTURE);
    SentryChainWindowClient client =
        new SentryChainWindowClient("https://sentry-api.kalxas.com", "Basic x", transport);
    SentryAdoptionOracle oracle = new SentryAdoptionOracle("preview", client, 30);

    oracle.verdict(104, "h104");
    oracle.verdict(105, "h105b");
    oracle.verdict(108, "h108");
    oracle.verdict(4_000_000, "never-seen");

    assertEquals(1, transport.calls.get(), "the window is fetched exactly once, then cached");
  }

  @Test
  void deadTransportIsAlsoOnlyHitOnce() {
    FailingTransport transport = new FailingTransport();
    SentryChainWindowClient client =
        new SentryChainWindowClient("https://sentry-api.kalxas.com", "Basic x", transport);
    SentryAdoptionOracle oracle = new SentryAdoptionOracle("preview", client, 30);

    oracle.verdict(104, "h104");
    oracle.verdict(105, "h105b");

    assertEquals(1, transport.calls.get(), "a failed fetch is not retried on every verdict() call");
  }

  // ---------------------------------------------------------------------------------------------
  // Fail-soft contract, asserted explicitly: sweep every hash in the fixture and confirm ORPHANED
  // is returned for EXACTLY the one genuinely-settled-off-spine case, never for anything ambiguous.
  // ---------------------------------------------------------------------------------------------

  @Test
  void noAmbiguousInputEverYieldsASpuriousOrphaned() {
    SentryAdoptionOracle oracle = oracleOverFixture();
    Map<String, Long> allHashesWithHeights =
        Map.ofEntries(
            Map.entry("h100", 100L),
            Map.entry("h101", 101L),
            Map.entry("h102", 102L),
            Map.entry("h103", 103L),
            Map.entry("h104", 104L),
            Map.entry("h105", 105L),
            Map.entry("h106", 106L),
            Map.entry("h107", 107L),
            Map.entry("h108", 108L),
            Map.entry("h109", 109L),
            Map.entry("h105b", 105L), // the ONLY expected ORPHANED
            Map.entry("h108b", 108L), // settled sibling missing → must stay UNKNOWN
            Map.entry("never-seen", 4_000_000L));

    allHashesWithHeights.forEach(
        (hash, height) -> {
          AdoptionStatus status = oracle.verdict(height, hash);
          if (hash.equals("h105b")) {
            assertEquals(AdoptionStatus.ORPHANED, status, hash);
          } else {
            assertNotEquals(AdoptionStatus.ORPHANED, status, hash + " must never be ORPHANED");
          }
        });
  }

  // ---------------------------------------------------------------------------------------------
  // Integration: SentryAdoptionOracle plugs directly into ForgeAdoptionAuthoritative.refresh —
  // the SAME merge logic (idempotency, settle-window guard, two-strike ORPHANED confirm) the
  // Koios/KleioScan path uses. refresh() already accepts an injected ForgeAdoptionOracle (no
  // overload was needed), so this proves the wiring end to end.
  // ---------------------------------------------------------------------------------------------

  @Test
  void drivesForgeAdoptionAuthoritativeRefreshLikeAnyOtherOracle() {
    SentryAdoptionOracle oracle = oracleOverFixture();
    SettlePredicate allSettled = slot -> true; // the oracle's own settleDepth gate already applies
    List<ForgedBlock> forged =
        List.of(
            new ForgedBlock(104, "h104", 1004), // settled, on spine -> ADOPTED
            new ForgedBlock(105, "h105b", 1005), // settled, off-spine w/ sibling -> ORPHANED
            new ForgedBlock(108, "h108", 1008)); // not yet settled -> UNKNOWN, pending

    List<Verdict> verdicts =
        ForgeAdoptionAuthoritative.refresh(
            forged,
            Map.of(),
            allSettled,
            oracle,
            () -> "2026-07-22T00:00:00Z",
            () -> {},
            Duration.ofMinutes(10));

    assertEquals(3, verdicts.size());
    assertEquals(AdoptionStatus.ADOPTED, verdicts.get(0).status());
    // FORGE-2 two-strike: a single ORPHANED answer is provisional (UNKNOWN with an orphan-since
    // marker), same as the Koios path — refresh() treats every oracle identically.
    assertEquals(AdoptionStatus.UNKNOWN, verdicts.get(1).status());
    assertEquals(AdoptionStatus.UNKNOWN, verdicts.get(2).status());
  }
}
