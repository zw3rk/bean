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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Increment 4a: the DRep accepted-ratio of the vote tally, ported verbatim from upstream {@code
 * dRepAcceptedRatio} (cardano-ledger {@code Conway/Rules/Ratify.hs}). The contract under test:
 * always-abstain stake and explicit-Abstain votes are removed from the total; a DRep that did not
 * vote sits in the denominator only (counts as No); always-no-confidence stake joins the numerator
 * only for a {@code NoConfidence} action (otherwise the denominator); an expired DRep is ignored
 * entirely. The ratio is {@code yes / totalExcludingAbstain}, or 0 when the total is 0.
 */
final class VoteTallyTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static DRep.Credentialed drep(int b) {
    return new DRep.Credentialed(key(b));
  }

  // A distribution with two voting DReps, one non-voter, plus both pseudo-DReps.
  private static DRepStakeDistribution distr() {
    Map<DRep, Long> m = new LinkedHashMap<>();
    m.put(drep(0xA1), 100L); // votes Yes (in the tests below)
    m.put(drep(0xB1), 200L); // votes No
    m.put(drep(0xC1), 50L); // does not vote
    m.put(new DRep.Abstain(), 30L);
    m.put(new DRep.NoConfidence(), 40L);
    return new DRepStakeDistribution(m);
  }

  @Test
  void countsYesNonVoterAsDenomAndExcludesAbstain() {
    Map<Credential, Vote> votes = Map.of(key(0xA1), Vote.YES, key(0xB1), Vote.NO);
    // yes = 100 (A1). total = 100 (A1) + 200 (B1) + 50 (C1 non-voter) + 40 (NoConf, denom since the
    // action is not NoConfidence). Abstain pseudo (30) excluded. → 100 / 390 = 10/39.
    Ratio r = VoteTally.dRepAcceptedRatio(distr(), votes, false, c -> false);
    assertEquals(0, r.compareTo(Ratio.of(10, 39)));
  }

  @Test
  void explicitAbstainVoteIsRemovedFromTotal() {
    Map<Credential, Vote> votes =
        Map.of(key(0xA1), Vote.YES, key(0xB1), Vote.ABSTAIN, key(0xC1), Vote.NO);
    // B1's explicit Abstain removes its 200 from the total entirely.
    // yes = 100 (A1). total = 100 (A1) + 50 (C1 No) + 40 (NoConf denom) = 190. → 100/190 = 10/19.
    Ratio r = VoteTally.dRepAcceptedRatio(distr(), votes, false, c -> false);
    assertEquals(0, r.compareTo(Ratio.of(10, 19)));
  }

  @Test
  void alwaysNoConfidenceCountsYesOnlyForNoConfidenceAction() {
    Map<Credential, Vote> votes = Map.of(key(0xA1), Vote.YES, key(0xB1), Vote.NO);
    // NoConfidence action: the NoConfidence pseudo-DRep (40) now joins the numerator.
    // yes = 100 + 40 = 140. total = 100 + 200 + 50 + 40 = 390. → 140/390 = 14/39.
    Ratio r = VoteTally.dRepAcceptedRatio(distr(), votes, true, c -> false);
    assertEquals(0, r.compareTo(Ratio.of(14, 39)));
  }

  @Test
  void expiredDRepIsIgnoredEntirely() {
    Map<Credential, Vote> votes = Map.of(key(0xA1), Vote.YES, key(0xB1), Vote.NO);
    // B1 expired → dropped from both yes and total.
    // yes = 100 (A1). total = 100 (A1) + 50 (C1) + 40 (NoConf denom) = 190. → 100/190 = 10/19.
    Ratio r = VoteTally.dRepAcceptedRatio(distr(), votes, false, c -> c.equals(key(0xB1)));
    assertEquals(0, r.compareTo(Ratio.of(10, 19)));
  }

  @Test
  void zeroTotalGivesZeroRatio() {
    // Only an always-abstain delegation exists → total is 0 → ratio 0 (upstream %? rule).
    DRepStakeDistribution onlyAbstain =
        new DRepStakeDistribution(Map.of(new DRep.Abstain(), 1_000L));
    Ratio r = VoteTally.dRepAcceptedRatio(onlyAbstain, Map.of(), false, c -> false);
    assertEquals(0, r.compareTo(Ratio.ZERO));
  }

  @Test
  void acceptsIffRatioMeetsThreshold() {
    Ratio r = VoteTally.dRepAcceptedRatio(distr(), Map.of(key(0xA1), Vote.YES), false, c -> false);
    // ratio = 100/390. A 0.2 threshold (2/10) is met (100/390 ≈ 0.256); a 0.3 threshold is not.
    assertTrue(VoteTally.accepts(r, Ratio.of(2, 10)));
    assertFalse(VoteTally.accepts(r, Ratio.of(3, 10)));
  }

  // ---- SPO accepted ratio (increment 4b) ------------------------------------------------------

  private static VoteTally.PoolVote pool(long stake, Vote vote, VoteTally.DefaultVote dflt) {
    return new VoteTally.PoolVote(stake, vote, dflt);
  }

  @Test
  void spoCountsYesAndExcludesAbstainFromDenominator() {
    // yes pool 100, no pool 200, abstain pool 50. totalActive = 350.
    // denom = 350 - 50 (abstain) = 300. yes = 100. → 100/300 = 1/3.
    var pools =
        List.of(
            pool(100L, Vote.YES, VoteTally.DefaultVote.NO),
            pool(200L, Vote.NO, VoteTally.DefaultVote.NO),
            pool(50L, Vote.ABSTAIN, VoteTally.DefaultVote.NO));
    Ratio r = VoteTally.spoAcceptedRatio(pools, 350L, false, false, false);
    assertEquals(0, r.compareTo(Ratio.of(1, 3)));
  }

  @Test
  void spoNonVoterOnHardForkCountsAsNoNotAbstain() {
    // HardForkInitiation: a non-voting pool is a No (stays in the denominator), regardless of its
    // default vote. yes 100, non-voter 300 (default Abstain, but ignored for HF). totalActive 400.
    // denom = 400 - 0 = 400. → 100/400 = 1/4.
    var pools =
        List.of(
            pool(100L, Vote.YES, VoteTally.DefaultVote.NO),
            pool(300L, null, VoteTally.DefaultVote.ABSTAIN));
    Ratio r = VoteTally.spoAcceptedRatio(pools, 400L, true, false, false);
    assertEquals(0, r.compareTo(Ratio.of(1, 4)));
  }

  @Test
  void spoNonVoterAppliesDefaultVoteOffHardFork() {
    // Not a hard fork, not bootstrap. Non-voters fall back to their default vote:
    //   default Abstain        → abstain (out of denom)
    //   default NoConfidence   → Yes  IFF the action is NoConfidence, else No
    //   default No             → No (denom)
    var pools =
        List.of(
            pool(100L, Vote.YES, VoteTally.DefaultVote.NO),
            pool(40L, null, VoteTally.DefaultVote.ABSTAIN),
            pool(60L, null, VoteTally.DefaultVote.NO_CONFIDENCE),
            pool(50L, null, VoteTally.DefaultVote.NO));
    long total = 250L;
    // NoConfidence action: default-NoConfidence pool (60) → yes. abstain = 40.
    // yes = 100 + 60 = 160. denom = 250 - 40 = 210. → 160/210 = 16/21.
    Ratio nc = VoteTally.spoAcceptedRatio(pools, total, false, true, false);
    assertEquals(0, nc.compareTo(Ratio.of(16, 21)));
    // Other action: default-NoConfidence pool (60) → No. yes = 100. denom = 250 - 40 = 210.
    // → 100/210 = 10/21.
    Ratio other = VoteTally.spoAcceptedRatio(pools, total, false, false, false);
    assertEquals(0, other.compareTo(Ratio.of(10, 21)));
  }

  @Test
  void spoBootstrapNonVoterAbstains() {
    // In the Conway bootstrap phase a non-voting pool abstains (out of the denom), default ignored.
    var pools =
        List.of(
            pool(100L, Vote.YES, VoteTally.DefaultVote.NO),
            pool(300L, null, VoteTally.DefaultVote.NO_CONFIDENCE));
    // abstain = 300. denom = 400 - 300 = 100. yes = 100. → 100/100 = 1.
    Ratio r = VoteTally.spoAcceptedRatio(pools, 400L, false, true, true);
    assertEquals(0, r.compareTo(Ratio.ONE));
  }

  @Test
  void spoZeroDenominatorGivesZero() {
    // Every pool abstains → denom 0 → ratio 0.
    var pools = List.of(pool(100L, Vote.ABSTAIN, VoteTally.DefaultVote.NO));
    Ratio r = VoteTally.spoAcceptedRatio(pools, 100L, false, false, false);
    assertEquals(0, r.compareTo(Ratio.ZERO));
  }

  // ---- committee accepted ratio (increment 4c) ------------------------------------------------

  private static VoteTally.CommitteeVote cc(boolean counts, Vote vote) {
    return new VoteTally.CommitteeVote(counts, vote);
  }

  @Test
  void committeeCountsMembersAndExcludesAbstain() {
    // Count-based (1 per member): 1 Yes, 1 No, 1 non-voter, 1 Abstain.
    // yes = 1. total = 1 (Yes) + 1 (No) + 1 (non-voter) = 3 (Abstain removed). → 1/3.
    var members =
        List.of(cc(true, Vote.YES), cc(true, Vote.NO), cc(true, null), cc(true, Vote.ABSTAIN));
    Ratio r = VoteTally.committeeAcceptedRatio(members);
    assertEquals(0, r.compareTo(Ratio.of(1, 3)));
  }

  @Test
  void committeeExcludesNonCountingMembers() {
    // Expired / resigned / no-hot-credential members do not count at all.
    var members =
        List.of(
            cc(true, Vote.YES),
            cc(false, Vote.NO), // expired/resigned — ignored
            cc(false, null));
    // yes = 1, total = 1. → 1/1.
    Ratio r = VoteTally.committeeAcceptedRatio(members);
    assertEquals(0, r.compareTo(Ratio.ONE));
  }

  @Test
  void committeeAllAbstainGivesZero() {
    var members = List.of(cc(true, Vote.ABSTAIN), cc(true, Vote.ABSTAIN));
    Ratio r = VoteTally.committeeAcceptedRatio(members);
    assertEquals(0, r.compareTo(Ratio.ZERO));
  }

  // ---- GOV26-2: no active member (all expired/resigned) ---------------------------------------
  // Upstream Ratify.hs:139-145 judges committeeAcceptedRatio = 0 against the threshold, so any
  // zero threshold 0/d is satisfied while a positive one is not.

  @Test
  void gov26_2_noActiveMemberGivesZeroRatio() {
    var members = List.of(cc(false, Vote.YES), cc(false, null));
    Ratio r = VoteTally.committeeAcceptedRatio(members);
    assertEquals(0, r.compareTo(Ratio.ZERO));
  }

  @Test
  void gov26_2_zeroOverOneAcceptsWhenNoneActive() {
    Ratio r = VoteTally.committeeAcceptedRatio(List.of());
    assertTrue(VoteTally.accepts(r, Ratio.of(0, 1)), "0 >= 0/1 with active == 0");
  }

  @Test
  void gov26_2_zeroOverAnyDenominatorAcceptsWhenNoneActive() {
    Ratio r = VoteTally.committeeAcceptedRatio(List.of());
    assertTrue(VoteTally.accepts(r, Ratio.of(0, 5)), "0 >= 0/5 with active == 0");
  }

  @Test
  void gov26_2_oneHalfRejectsWhenNoneActive() {
    Ratio r = VoteTally.committeeAcceptedRatio(List.of());
    assertFalse(VoteTally.accepts(r, Ratio.of(1, 2)), "0 < 1/2 with active == 0");
  }
}
