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
}
