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
package com.zw3rk.bean.consensus.peras;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Decision-table port of upstream {@code Test/Consensus/Peras/Cert/Inclusion.hs}: the model
 * there is {@code noTwoAgo && notExpired && newer}; these tests assert the same algebra plus the
 * narrative cases (steady state carries no cert; cooldown entry includes; on-chain never repeats).
 */
class PerasCertInclusionTest {

  // A=4 (certMaxRounds) unless a test says otherwise.
  private static final PerasParams PARAMS = PerasP3TestSupport.params(3, 5, 10, 4, 30);

  private static PerasCertInclusion.View view(
      PerasParams params, long curr, long latestRound, Optional<Long> onChain, Set<Long> certIds) {
    java.util.Set<PerasRoundNo> ids = new java.util.HashSet<>();
    for (long id : certIds) {
      ids.add(new PerasRoundNo(id));
    }
    return new PerasCertInclusion.View(
        params,
        new PerasRoundNo(curr),
        PerasP3TestSupport.cert(latestRound, 100, 5),
        onChain.map(PerasRoundNo::new),
        ids);
  }

  @Test
  void steadyStateCertFromTwoRoundsAgoCarriesNoCert() {
    // curr=10, cert DB holds round 8 (=curr-2): noCertsFromTwoRoundsAgo fails -> empty cert.
    var v = view(PARAMS, 10, 9, Optional.of(8L), Set.of(8L, 9L));
    assertFalse(PerasCertInclusion.noCertsFromTwoRoundsAgo(v));
    var decision = PerasCertInclusion.needCert(v);
    var no = assertInstanceOf(PerasCertInclusion.InclusionDecision.DoNotIncludeCert.class, decision);
    assertTrue(no.failedRules().stream()
        .anyMatch(r -> r instanceof PerasCertInclusion.InclusionRule.NoCertsFromTwoRoundsAgo));
  }

  @Test
  void enteringCooldownIncludesLatestCert() {
    // curr=10, no cert for round 8 seen (cooldown entry), latest seen round 9 not expired
    // (10 <= 4+9) and newer than on-chain 7: include round 9.
    var v = view(PARAMS, 10, 9, Optional.of(7L), Set.of(9L));
    var decision = PerasCertInclusion.needCert(v);
    var include = assertInstanceOf(PerasCertInclusion.InclusionDecision.IncludeCert.class, decision);
    assertEquals(9L, include.cert().roundNo().value());
    assertEquals(3, include.satisfiedRules().size());
  }

  @Test
  void alreadyOnChainCertNeverReIncluded() {
    // Latest seen (9) equals on-chain (9): not strictly newer -> no inclusion.
    var v = view(PARAMS, 10, 9, Optional.of(9L), Set.of(9L));
    assertFalse(PerasCertInclusion.latestCertSeenIsNewerThanLatestCertOnChain(v));
    assertInstanceOf(
        PerasCertInclusion.InclusionDecision.DoNotIncludeCert.class, PerasCertInclusion.needCert(v));
  }

  @Test
  void nothingOnChainIsNewerByDefinition() {
    var v = view(PARAMS, 10, 9, Optional.empty(), Set.of(9L));
    assertTrue(PerasCertInclusion.latestCertSeenIsNewerThanLatestCertOnChain(v));
    assertInstanceOf(
        PerasCertInclusion.InclusionDecision.IncludeCert.class, PerasCertInclusion.needCert(v));
  }

  @Test
  void roundsZeroAndOneNeverInclude() {
    // noCertsFromTwoRoundsAgo is vacuously FALSE below round 2 (upstream), even with empty DB.
    for (long curr : new long[] {0L, 1L}) {
      var v = view(PARAMS, curr, 0, Optional.empty(), Set.of());
      assertFalse(PerasCertInclusion.noCertsFromTwoRoundsAgo(v), "curr=" + curr);
      assertInstanceOf(
          PerasCertInclusion.InclusionDecision.DoNotIncludeCert.class,
          PerasCertInclusion.needCert(v));
    }
    // Round 2 with no round-0 cert held: component flips true.
    var v2 = view(PARAMS, 2, 1, Optional.empty(), Set.of(1L));
    assertTrue(PerasCertInclusion.noCertsFromTwoRoundsAgo(v2));
  }

  @Test
  void expiredLatestCertWithheldAtBoundary() {
    // A=4, latest round 5: deadline 9. curr 9 includes (<=), curr 10 expired.
    assertTrue(PerasCertInclusion.latestCertSeenIsNotExpired(view(PARAMS, 9, 5, Optional.empty(), Set.of())));
    assertFalse(PerasCertInclusion.latestCertSeenIsNotExpired(view(PARAMS, 10, 5, Optional.empty(), Set.of())));
    var v = view(PARAMS, 10, 5, Optional.empty(), Set.of(5L));
    var no = assertInstanceOf(
        PerasCertInclusion.InclusionDecision.DoNotIncludeCert.class, PerasCertInclusion.needCert(v));
    assertTrue(no.failedRules().stream()
        .anyMatch(r -> r instanceof PerasCertInclusion.InclusionRule.LatestCertSeenIsNotExpired));
  }

  @Test
  void modelConformanceSweepMatchesUpstreamAlgebra() {
    Random rnd = new Random(1640L);
    for (int i = 0; i < 2000; i++) {
      long a = 1 + rnd.nextInt(6);
      var params = PerasP3TestSupport.params(3, 5, 10, a, 30);
      long curr = rnd.nextInt(4) == 0 ? rnd.nextInt(3) : rnd.nextInt(40);
      long latest = Math.max(0, curr + rnd.nextInt(21) - 10);
      Optional<Long> onChain =
          rnd.nextInt(5) == 0 ? Optional.empty() : Optional.of(Math.max(0, curr + rnd.nextInt(21) - 10));
      boolean hasTwoAgo = rnd.nextBoolean();
      Set<Long> ids = hasTwoAgo && curr >= 2 ? Set.of(curr - 2) : Set.of();
      var v = view(params, curr, latest, onChain, ids);

      boolean expNoTwoAgo = curr < 2 ? false : !ids.contains(curr - 2);
      boolean expNotExpired = curr <= a + latest;
      boolean expNewer = onChain.isEmpty() || latest > onChain.get();
      boolean expected = expNoTwoAgo && expNotExpired && expNewer;

      assertEquals(expNoTwoAgo, PerasCertInclusion.noCertsFromTwoRoundsAgo(v), "noTwoAgo i=" + i);
      assertEquals(expNotExpired, PerasCertInclusion.latestCertSeenIsNotExpired(v), "notExpired i=" + i);
      assertEquals(
          expNewer, PerasCertInclusion.latestCertSeenIsNewerThanLatestCertOnChain(v), "newer i=" + i);
      var decision = PerasCertInclusion.needCert(v);
      assertEquals(expected, decision.shouldInclude(),
          "include i=" + i + " curr=" + curr + " latest=" + latest + " onChain=" + onChain
              + " ids=" + ids + " a=" + a);
      if (expected) {
        var include = assertInstanceOf(PerasCertInclusion.InclusionDecision.IncludeCert.class, decision);
        assertEquals(latest, include.cert().roundNo().value());
      }
    }
  }
}
