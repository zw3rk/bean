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

import java.nio.file.Path;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Decision-table port of upstream {@code Test/Consensus/Peras/Voting/Rules.hs}: the model there
 * computes (vr1a, vr1b, vr2a, vr2b) directly; these tests assert the same algebra through the
 * public rules, plus the unadopted-fork VR-1B regression and the bootstrap seam.
 */
class PerasVotingRulesTest {

  // R=3, K=5, L=10, A=4, X=30 unless a test says otherwise.
  private static final PerasParams PARAMS = PerasP3TestSupport.params(3, 5, 10, 4, 30);
  private static final PerasBoostedBlock CANDIDATE = PerasP3TestSupport.boosted(500, 7);

  private static PerasVotingRules.View view(
      PerasParams params,
      long currRound,
      Optional<PerasVotingRules.LatestCertSeen> seen,
      Optional<Long> onChainRound) {
    return new PerasVotingRules.View(
        params,
        new PerasRoundNo(currRound),
        seen,
        onChainRound.map(PerasRoundNo::new),
        CANDIDATE);
  }

  private static PerasVotingRules.LatestCertSeen seen(
      long certRound, long arrivalSlot, long roundStartSlot, boolean extendsCert) {
    return new PerasVotingRules.LatestCertSeen(
        PerasP3TestSupport.cert(certRound, 400, 3), arrivalSlot, roundStartSlot, extendsCert);
  }

  // ---- VR-1A -----------------------------------------------------------------------------

  @Test
  void vr1aPreviousRoundInTimeVotes() {
    // cert round 9 seen in curr 10, arrival 1000+30 == boundary (<= roundStart+X) holds.
    var v = view(PARAMS, 10, Optional.of(seen(9, 1030, 1000, true)), Optional.empty());
    assertTrue(PerasVotingRules.vr1a(v));
    assertTrue(PerasVotingRules.vr1b(v));
    var decision = PerasVotingRules.isPerasVotingAllowed(v);
    var vote = assertInstanceOf(PerasVotingRules.VotingDecision.VoteFor.class, decision);
    assertEquals(new PerasRoundNo(10), vote.roundNo());
    assertEquals(CANDIDATE, vote.boostedBlock());
    assertEquals(
        java.util.List.of(new PerasVotingRules.VotingRule.Vr1a(), new PerasVotingRules.VotingRule.Vr1b()),
        vote.satisfiedRules());
  }

  @Test
  void vr1aArrivalOneSlotLateFails() {
    var v = view(PARAMS, 10, Optional.of(seen(9, 1031, 1000, true)), Optional.empty());
    assertFalse(PerasVotingRules.vr1a(v));
    assertInstanceOf(
        PerasVotingRules.VotingDecision.DoNotVote.class, PerasVotingRules.isPerasVotingAllowed(v));
  }

  @Test
  void vr1aWrongRoundFailsEvenWhenInTime() {
    // cert from curr-2 (or curr itself) never satisfies VR-1A sub-rule 1.
    assertFalse(PerasVotingRules.vr1a(view(PARAMS, 10, Optional.of(seen(8, 1000, 900, true)), Optional.empty())));
    assertFalse(PerasVotingRules.vr1a(view(PARAMS, 10, Optional.of(seen(10, 1000, 1000, true)), Optional.empty())));
    assertFalse(PerasVotingRules.vr1a(view(PARAMS, 10, Optional.of(seen(11, 1000, 1000, true)), Optional.empty())));
  }

  @Test
  void vr1aOriginSeenOnlyRoundZero() {
    assertTrue(PerasVotingRules.vr1a(view(PARAMS, 0, Optional.empty(), Optional.empty())));
    assertFalse(PerasVotingRules.vr1a(view(PARAMS, 1, Optional.empty(), Optional.empty())));
  }

  @Test
  void vr1bCandidateNotExtendingFailsHappyPath() {
    var v = view(PARAMS, 10, Optional.of(seen(9, 1000, 1000, false)), Optional.empty());
    assertTrue(PerasVotingRules.vr1a(v));
    assertFalse(PerasVotingRules.vr1b(v));
    var no = assertInstanceOf(
        PerasVotingRules.VotingDecision.DoNotVote.class, PerasVotingRules.isPerasVotingAllowed(v));
    assertTrue(no.failedRules().contains(new PerasVotingRules.VotingRule.Vr1b()));
  }

  @Test
  void vr1bOriginSeenVacuous() {
    assertTrue(PerasVotingRules.vr1b(view(PARAMS, 0, Optional.empty(), Optional.empty())));
  }

  // ---- VR-2A -----------------------------------------------------------------------------

  @Test
  void vr2aBoundaryCertPlusR() {
    // R=3: cert round 7 -> 7+3=10 <= curr 10 holds; curr 9 fails.
    assertTrue(PerasVotingRules.vr2a(view(PARAMS, 10, Optional.of(seen(7, 0, 0, true)), Optional.empty())));
    assertFalse(PerasVotingRules.vr2a(view(PARAMS, 9, Optional.of(seen(7, 0, 0, true)), Optional.empty())));
  }

  @Test
  void vr2aOriginSeenRequiresRleCurr() {
    assertTrue(PerasVotingRules.vr2a(view(PARAMS, 3, Optional.empty(), Optional.empty())));
    assertFalse(PerasVotingRules.vr2a(view(PARAMS, 2, Optional.empty(), Optional.empty())));
  }

  // ---- VR-2B -----------------------------------------------------------------------------

  @Test
  void vr2bExactCongruenceAndStrictlyGreater() {
    // K=5: on-chain 5, curr 10 (diff 5, c>=1 implied) holds; curr 11 no; curr==onChain no.
    assertTrue(PerasVotingRules.vr2b(view(PARAMS, 10, Optional.empty(), Optional.of(5L))));
    assertTrue(PerasVotingRules.vr2b(view(PARAMS, 15, Optional.empty(), Optional.of(5L))));
    assertFalse(PerasVotingRules.vr2b(view(PARAMS, 11, Optional.empty(), Optional.of(5L))));
    assertTrue(PerasVotingRules.vr2b(view(PARAMS, 10, Optional.empty(), Optional.of(0L))));
    assertFalse(PerasVotingRules.vr2b(view(PARAMS, 5, Optional.empty(), Optional.of(5L))));
    // c = curr / K (upstream existential quotient).
    assertEquals(
        new PerasRoundNo(2),
        PerasVotingRules.vr2bQuotient(view(PARAMS, 10, Optional.empty(), Optional.of(5L))));
  }

  @Test
  void vr2bOriginFirstRecoveryAtKMinusOne() {
    // K=5, Origin=-1: curr mod 5 == 4; first fire at round 4 == K-1.
    assertTrue(PerasVotingRules.vr2b(view(PARAMS, 4, Optional.empty(), Optional.empty())));
    assertFalse(PerasVotingRules.vr2b(view(PARAMS, 3, Optional.empty(), Optional.empty())));
    assertFalse(PerasVotingRules.vr2b(view(PARAMS, 5, Optional.empty(), Optional.empty())));
    assertTrue(PerasVotingRules.vr2b(view(PARAMS, 9, Optional.empty(), Optional.empty())));
  }

  @Test
  void vr2FullCooldownExitVotesWithQuotient() {
    // seen cert round 7 (7+3<=10 VR-2A), on-chain 5 (VR-2B), K=5.
    var v = view(PARAMS, 10, Optional.of(seen(7, 0, 0, false)), Optional.of(5L));
    var vote = assertInstanceOf(
        PerasVotingRules.VotingDecision.VoteFor.class, PerasVotingRules.isPerasVotingAllowed(v));
    assertEquals(
        java.util.List.of(
            new PerasVotingRules.VotingRule.Vr2a(), new PerasVotingRules.VotingRule.Vr2b(new PerasRoundNo(2))),
        vote.satisfiedRules());
  }

  @Test
  void bootstrapRecoveryOriginSeenAtKMinusOne() {
    // Origin seen + Origin on-chain, curr=4: VR-2A (3<=4) && VR-2B (4 mod5==4) -> vote.
    var v = view(PARAMS, 4, Optional.empty(), Optional.empty());
    assertInstanceOf(
        PerasVotingRules.VotingDecision.VoteFor.class, PerasVotingRules.isPerasVotingAllowed(v));
  }

  @Test
  void bootstrapPolicySeamGatesOriginRecovery() {
    var v = view(PARAMS, 4, Optional.empty(), Optional.empty());
    // A policy that refuses bootstrap recovery blocks VR-2B even at K-1.
    var denied = PerasVotingRules.isPerasVotingAllowed(v, (curr, params) -> false);
    assertInstanceOf(PerasVotingRules.VotingDecision.DoNotVote.class, denied);
    // STRICT_UPSTREAM ignores a configured bootstrap round...
    var withBootstrap = PARAMS.withBootstrapRound(100);
    var vb = view(withBootstrap, 4, Optional.empty(), Optional.empty());
    assertInstanceOf(
        PerasVotingRules.VotingDecision.VoteFor.class,
        PerasVotingRules.isPerasVotingAllowed(vb, PerasBootstrapPolicy.STRICT_UPSTREAM));
    // ...while the params-derived default refuses recovery before bootstrapRound=100.
    assertInstanceOf(
        PerasVotingRules.VotingDecision.DoNotVote.class, PerasVotingRules.isPerasVotingAllowed(vb));
    var vb100 = view(withBootstrap, 104, Optional.empty(), Optional.empty());
    assertTrue(PerasVotingRules.vr2b(vb100));
  }

  @Test
  void kZeroVr2bFalseNoDivideByZero() {
    var p = PerasP3TestSupport.params(3, 0, 10, 4, 30);
    assertFalse(PerasVotingRules.vr2b(view(p, 10, Optional.empty(), Optional.of(5L))));
    assertFalse(PerasVotingRules.vr2b(view(p, 0, Optional.empty(), Optional.empty())));
  }

  // ---- candidate horizon (L) -------------------------------------------------------------

  @Test
  void candidateSlotHorizonSaturatesAtZero() {
    assertEquals(990L, PerasVotingRules.candidateSlotHorizon(1000L, PARAMS)); // L=10
    assertEquals(0L, PerasVotingRules.candidateSlotHorizon(10L, PARAMS));
    assertEquals(0L, PerasVotingRules.candidateSlotHorizon(5L, PARAMS)); // never underflows
    assertEquals(0L, PerasVotingRules.candidateSlotHorizon(0L, PARAMS));
  }

  // ---- upstream model conformance (deterministic sweep) ----------------------------------

  @Test
  void modelConformanceSweepMatchesUpstreamAlgebra() {
    Random rnd = new Random(0140L);
    for (int i = 0; i < 2000; i++) {
      long r = 1 + rnd.nextInt(5);
      long k = 1 + rnd.nextInt(6);
      long x = 1 + rnd.nextInt(40);
      var params = PerasP3TestSupport.params(r, k, 10, 4, x);
      long curr = rnd.nextInt(40);
      Optional<PerasVotingRules.LatestCertSeen> seenOpt;
      boolean seenOrigin = rnd.nextInt(5) == 0;
      boolean vr1a;
      boolean vr1b;
      boolean vr2a;
      if (seenOrigin) {
        seenOpt = Optional.empty();
        vr1a = curr == 0;
        vr1b = true;
        vr2a = r <= curr;
      } else {
        long certRound = Math.max(0, curr + rnd.nextInt(21) - 10);
        long roundStart = rnd.nextInt(10_000);
        long arrival = rnd.nextInt(10_000);
        boolean extendsCert = rnd.nextBoolean();
        seenOpt = Optional.of(seen(certRound, arrival, roundStart, extendsCert));
        vr1a = curr == certRound + 1 && arrival <= roundStart + x;
        vr1b = extendsCert;
        vr2a = certRound + r <= curr;
      }
      Optional<Long> onChain;
      boolean vr2b;
      if (rnd.nextInt(5) == 0) {
        onChain = Optional.empty();
        vr2b = curr % k == k - 1;
      } else {
        long onChainRound = Math.max(0, curr + rnd.nextInt(21) - 10);
        onChain = Optional.of(onChainRound);
        vr2b = curr > onChainRound && curr % k == onChainRound % k;
      }
      var v = view(params, curr, seenOpt, onChain);
      boolean expectedVote = (vr1a && vr1b) || (vr2a && vr2b);
      var decision = PerasVotingRules.isPerasVotingAllowed(v);
      assertEquals(expectedVote, decision.shouldVote(),
          "i=" + i + " curr=" + curr + " r=" + r + " k=" + k + " x=" + x + " seenOrigin=" + seenOrigin
              + " onChain=" + onChain + " exp=(" + vr1a + "," + vr1b + "," + vr2a + "," + vr2b + ")");
      assertEquals(vr1a, PerasVotingRules.vr1a(v), "vr1a i=" + i);
      assertEquals(vr1b, PerasVotingRules.vr1b(v), "vr1b i=" + i);
      assertEquals(vr2a, PerasVotingRules.vr2a(v), "vr2a i=" + i);
      assertEquals(vr2b, PerasVotingRules.vr2b(v), "vr2b i=" + i);
    }
  }

  // ---- unadopted-fork VR-1B regression (CertStore fix) ------------------------------------

  @Test
  void unadoptedForkBelowImmTipFailsVr1b(@TempDir Path dir) throws Exception {
    // Cert boosts slot 50; immTip advanced to 100, but (50, hash) is NOT in the immutable DB
    // (it lives on an unadopted fork). Upstream's volatile-GC fallthrough would vacuously
    // accept; the corrected check must refuse.
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      var cert = PerasP3TestSupport.cert(9, 50, 11);
      store.addCert(cert, 123L);
      store.pruneStrictlyBefore(100L); // cert point 50 < 100: pruned from index, latest retained
      assertFalse(store.cert(new PerasRoundNo(9)).isPresent());
      boolean onChain = store.hasCertOnChain(
          new PerasRoundNo(9),
          (slot, hash) -> false, // not in volatile suffix
          (slot, hash) -> false); // NOT in immutable DB either (unadopted fork)
      assertFalse(onChain, "unadopted fork below immTipSlot must fail VR-1B");
      // And the voting rule consuming that boolean therefore refuses VR-1.
      var seenVal = new PerasVotingRules.LatestCertSeen(cert, 1000, 990, onChain);
      var v = view(PARAMS, 10, Optional.of(seenVal), Optional.empty());
      assertFalse(PerasVotingRules.vr1b(v));
      assertInstanceOf(
          PerasVotingRules.VotingDecision.DoNotVote.class, PerasVotingRules.isPerasVotingAllowed(v));
    }
  }

  @Test
  void adoptedForkBelowImmTipPassesVr1b(@TempDir Path dir) throws Exception {
    try (var store = PerasCertStore.open(dir, PARAMS)) {
      var cert = PerasP3TestSupport.cert(9, 50, 11);
      store.addCert(cert, 123L);
      store.pruneStrictlyBefore(100L);
      // Immutable DB genuinely contains (50, hash): on-chain.
      assertTrue(store.hasCertOnChain(
          new PerasRoundNo(9), (slot, hash) -> false, (slot, hash) -> slot == 50));
      // Wrong hash in immutable DB: not on chain.
      assertFalse(store.hasCertOnChain(
          new PerasRoundNo(9),
          (slot, hash) -> false,
          (slot, hash) -> java.util.Arrays.equals(hash, PerasP3TestSupport.hash32(99))));
    }
  }
}
