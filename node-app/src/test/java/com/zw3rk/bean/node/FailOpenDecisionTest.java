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

import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * #77: the PURE fail-open classifier ({@link FailOpenDecision}). Exhaustively pins the ban-vs-open
 * decision without any live peers — the safety-critical core of the follow-path durability fix.
 *
 * <p>Positive (fail-open fires): a quorum of distinct peers, and/or a configured seed, all reject
 * the same header ⇒ it is a likely bean bug, do not ban. Negative (adversary preserved): a single /
 * sub-quorum non-seed peer ⇒ still {@code BAN}, exactly as today.
 */
final class FailOpenDecisionTest {

  private static final Set<String> SEEDS = Set.of("seedA", "seedB");
  private static final int Q = FailOpenDecision.DEFAULT_QUORUM; // 3

  // ---- NEGATIVE: a single / sub-quorum adversary is still banned (safety invariant) ----

  @Test
  void singleNonSeedRejectorIsBanned() {
    FailOpenDecision.Result d = FailOpenDecision.classify(Set.of("adv1"), SEEDS, Q);
    assertTrue(d.ban(), "one non-seed rejector is a lone adversary — still banned");
    assertFalse(d.failOpen());
    assertFalse(d.seedRejected());
    assertEquals(1, d.distinctRejectors());
  }

  @Test
  void subQuorumNonSeedRejectorsAreBanned() {
    // 2 distinct non-seed peers, quorum 3, no seed → still below the "many honest peers" bar.
    FailOpenDecision.Result d = FailOpenDecision.classify(Set.of("adv1", "adv2"), SEEDS, Q);
    assertTrue(d.ban(), "two colluding non-seed peers stay under quorum — banned");
    assertEquals(2, d.distinctRejectors());
  }

  // ---- POSITIVE: the strong "many honest peers / the seed agree" signal fails open ----

  @Test
  void quorumOfDistinctNonSeedRejectorsFailsOpen() {
    FailOpenDecision.Result d = FailOpenDecision.classify(Set.of("p1", "p2", "p3"), SEEDS, Q);
    assertTrue(
        d.failOpen(), "three distinct peers all rejecting the same header ⇒ likely bean bug");
    assertFalse(d.seedRejected(), "no seed among them — the quorum path alone fired");
    assertEquals(3, d.distinctRejectors());
  }

  @Test
  void aboveQuorumFailsOpen() {
    FailOpenDecision.Result d = FailOpenDecision.classify(Set.of("p1", "p2", "p3", "p4"), SEEDS, Q);
    assertTrue(d.failOpen());
  }

  @Test
  void aSingleSeedRejectorFailsOpen() {
    // The seed is the operator's trust anchor — even alone it must never be banned (banning it is
    // exactly what removed the last peer ahead and wedged the node in the outage).
    FailOpenDecision.Result d = FailOpenDecision.classify(Set.of("seedA"), SEEDS, Q);
    assertTrue(d.failOpen(), "the configured seed rejecting a header ⇒ fail open, never ban it");
    assertTrue(d.seedRejected());
    assertEquals(1, d.distinctRejectors());
  }

  @Test
  void seedAmongSubQuorumRejectorsFailsOpen() {
    // 2 rejectors (< quorum) but one is the seed → seed-inclusion triggers fail-open (the real
    // outage shape: the seed served the canonical block bean was rejecting).
    FailOpenDecision.Result d = FailOpenDecision.classify(Set.of("adv1", "seedB"), SEEDS, Q);
    assertTrue(d.failOpen(), "a seed among the rejectors fails open regardless of quorum");
    assertTrue(d.seedRejected());
  }

  // ---- boundary / config behaviour ----

  @Test
  void quorumBoundaryIsInclusive() {
    // Exactly at the quorum fails open; one below bans.
    assertTrue(FailOpenDecision.classify(Set.of("a", "b"), Set.of(), 2).failOpen());
    assertTrue(FailOpenDecision.classify(Set.of("a"), Set.of(), 2).ban());
  }

  @Test
  void emptySeedSetNeverTriggersSeedPath() {
    FailOpenDecision.Result d = FailOpenDecision.classify(Set.of("p1"), Set.of(), Q);
    assertFalse(d.seedRejected());
    assertTrue(d.ban(), "no seeds configured ⇒ only the distinct-peer quorum can fail open");
  }

  @Test
  void noRejectorsBans() {
    // Degenerate: an empty rejector set is below any quorum and has no seed → BAN (never spuriously
    // fails open on no evidence).
    FailOpenDecision.Result d = FailOpenDecision.classify(Set.of(), SEEDS, Q);
    assertTrue(d.ban());
    assertEquals(0, d.distinctRejectors());
  }
}
