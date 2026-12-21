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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.consensus.peras.PerasMetrics.SkipReason;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Nonce;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Wave P5 producer/aggregator gates: multi-node steady-state convergence with real BLS12-381
 * pools, vote-withholding cooldown lifecycle, peer-equivocation injection, crash-between-
 * fsync-and-diffuse recovery, split-brain boost semantics (incl. the unadopted-fork VR-1B
 * non-vacuous check — the Peras-side expression of "a boost never bypasses an acquisition/
 * parking gate"), and long-run GC boundedness.
 *
 * <p>Fixture committee: 5 pools, stakes 400/350/150/60/40 of 1000, target 5 — seats 0-3
 * persistent (weights 40/35/15/6%), seat 4 non-persistent. Quorum is tau+margin = 77/100.
 */
class PerasVotingLoopAggregatorTest {

  private static final long[] STAKES = {400, 350, 150, 60, 40};
  private static final PerasParams PARAMS =
      new PerasParams(
          2, 3, 90, 487, 30, new PerasWeight(15), PerasRational.of(3, 4), PerasRational.of(2, 100), 5);

  private static byte[] poolId(int i) {
    byte[] id = new byte[28];
    Arrays.fill(id, (byte) (i + 1));
    return id;
  }

  private static BigInteger secretKey(int i) {
    return BlsVote.secretKeyFromSeed(("peras-p5-key-" + i).getBytes(StandardCharsets.US_ASCII));
  }

  private static PerasCommittee committee() {
    Nonce nonce = new Nonce(new byte[32]);
    Arrays.fill(nonce.value(), (byte) 0x5A);
    List<PerasWfa.Entry> entries = new ArrayList<>();
    for (int i = 0; i < STAKES.length; i++) {
      entries.add(
          new PerasWfa.Entry(poolId(i), BigInteger.valueOf(STAKES[i]), BlsVote.publicKey(secretKey(i))));
    }
    PerasCommittee committee = PerasCommittee.of(0, nonce, entries, 5);
    assertTrue(committee.isPersistent(0) && committee.isPersistent(3) && !committee.isPersistent(4));
    return committee;
  }

  private static PerasEpochContextResolver.BoundedContext context(PerasCommittee committee) {
    return new PerasEpochContextResolver.BoundedContext(
        0, PerasRoundNo.ZERO, new PerasRoundNo(1000), committee, 0L, 90L);
  }

  private static byte[] hash32(int fill) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  private static PerasBoostedBlock boosted(long slot, int fill) {
    return PerasBoostedBlock.ofPoint(slot, hash32(fill));
  }

  /** One simulated node: own WAL, vote store, cert store, voting loop, aggregator. */
  private static final class Node implements AutoCloseable {
    final int pool;
    final PerasOwnVoteWal wal;
    final PerasVoteStore votes;
    final PerasCertStore certs;
    final PerasMetrics metrics;
    final PerasVotingLoop loop;
    final PerasCertAggregator aggregator;

    Node(int pool, Path dir, PerasEpochContextResolver resolver) throws IOException {
      this.pool = pool;
      this.wal = PerasOwnVoteWal.open(dir.resolve("wal"));
      this.certs = PerasCertStore.open(dir.resolve("certs"), PARAMS);
      this.votes =
          new PerasVoteStore(
              round -> resolver.resolve(round).resolvedContext().filter(c -> c.contains(round)),
              8,
              10_000,
              100_000,
              PerasRoundNo.ZERO);
      this.metrics = new PerasMetrics();
      this.loop =
          new PerasVotingLoop(
              new PerasVoterCredentials(poolId(pool), secretKey(pool)),
              PARAMS,
              PerasBootstrapPolicy.fromParams(PARAMS),
              resolver,
              certs,
              votes,
              wal,
              metrics);
      this.aggregator = new PerasCertAggregator(PARAMS, votes, certs, resolver, metrics, () -> 0L, null);
    }

    /** Simulate ObjectDiffusion-17 delivery of every vote this node holds for {@code round}. */
    void gossipRoundTo(Node peer, PerasRoundNo round) {
      peer.votes.advanceCurrentRound(round);
      for (PerasVote vote : votes.votesForRound(round)) {
        peer.votes.admit(vote);
      }
    }

    @Override
    public void close() throws IOException {
      votes.close();
      certs.close();
      wal.close();
    }
  }

  private static List<Node> nodes(Path tmp, int count, PerasEpochContextResolver resolver)
      throws IOException {
    List<Node> nodes = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      nodes.add(new Node(i, tmp.resolve("node" + i), resolver));
    }
    return nodes;
  }

  private static void gossipAll(List<Node> nodes, PerasRoundNo round) {
    for (Node from : nodes) {
      for (Node to : nodes) {
        if (from != to) {
          from.gossipRoundTo(to, round);
        }
      }
    }
  }

  private static PerasVotingLoop.VotingOutcome voteRound0(Node node, PerasBoostedBlock candidate)
      throws IOException {
    return node.loop.evaluate(
        PerasVotingLoop.Input.of(PerasRoundNo.ZERO, candidate, Optional.empty()));
  }

  @Test
  void multiNodeSteadyStateConvergesAndIncludesNoCert(@TempDir Path tmp) throws Exception {
    var resolver = new PerasEpochContextResolver(context(committee()));
    List<Node> nodes = nodes(tmp, 4, resolver);
    try {
      // Round 0 (Origin candidate): pools 0-3 vote, gossip, aggregate.
      for (Node node : nodes) {
        var outcome = voteRound0(node, PerasBoostedBlock.origin());
        assertTrue(outcome.voted(), "round0 vote: " + outcome);
      }
      gossipAll(nodes, PerasRoundNo.ZERO);
      PerasCert cert0 = null;
      for (Node node : nodes) {
        var outcome = node.aggregator.tryAggregate(PerasRoundNo.ZERO);
        assertEquals(PerasCertAggregator.Status.CERT_CREATED, outcome.status());
        if (cert0 == null) {
          cert0 = outcome.cert().orElseThrow();
        }
        assertEquals(cert0, outcome.cert().orElseThrow(), "all nodes forge the identical cert0");
        assertEquals(4, outcome.countedSeats());
      }
      assertTrue(new PerasCertVerifier(PARAMS).verify(committee(), cert0).valid());

      // Round 1: VR-1 happy path (prev-round cert seen in time, candidate extends it).
      PerasBoostedBlock candidate1 = boosted(90, 7);
      for (Node node : nodes) {
        var outcome =
            node.loop.evaluate(
                PerasVotingLoop.Input.withLatestCertSeen(
                    new PerasRoundNo(1),
                    candidate1,
                    Optional.empty(),
                    new PerasVotingRules.LatestCertSeen(cert0, 0L, 0L, true)));
        assertTrue(outcome.voted(), "round1 vote: " + outcome);
      }
      gossipAll(nodes, new PerasRoundNo(1));
      PerasCert cert1 = null;
      long fingerprint = 0;
      for (Node node : nodes) {
        var outcome = node.aggregator.tryAggregate(new PerasRoundNo(1));
        assertEquals(PerasCertAggregator.Status.CERT_CREATED, outcome.status());
        if (cert1 == null) {
          cert1 = outcome.cert().orElseThrow();
          fingerprint = node.certs.weightSnapshot().fingerprint();
        } else {
          assertEquals(cert1, outcome.cert().orElseThrow(), "identical cert1 on every node");
          assertEquals(
              fingerprint,
              node.certs.weightSnapshot().fingerprint(),
              "converged weight-snapshot fingerprint");
        }
        assertEquals(15L, node.certs.weightSnapshot().weightOf(candidate1));
        assertEquals(2, node.metrics.votesCast());
        assertEquals(0, node.metrics.equivocationGuardTriggeredCount());
      }

      // Steady state: a cert for curr-2 exists at round 2, so inclusion must NOT fire.
      var view =
          new PerasCertInclusion.View(
              PARAMS, new PerasRoundNo(2), cert1, Optional.empty(),
              Set.of(PerasRoundNo.ZERO, new PerasRoundNo(1)));
      assertFalse(
          PerasCertInclusion.needCert(view) instanceof
              PerasCertInclusion.InclusionDecision.IncludeCert,
          "no cert embedded in steady-state forged blocks");
    } finally {
      for (Node node : nodes) {
        node.close();
      }
    }
  }

  @Test
  void withholdingBelow25SurvivesAnd25PlusEntersCooldownThenRecoversViaVr2(@TempDir Path tmp)
      throws Exception {
    var committee = committee();
    var resolver = new PerasEpochContextResolver(context(committee));

    // <25% withheld: pools 3 (6%) + 4 (4%) offline ⇒ 90% participating ⇒ quorum, no cooldown.
    List<Node> nodes = nodes(tmp.resolve("a"), 3, resolver);
    try {
      for (Node node : nodes) {
        assertTrue(voteRound0(node, PerasBoostedBlock.origin()).voted());
      }
      gossipAll(nodes, PerasRoundNo.ZERO);
      var outcome = nodes.get(0).aggregator.tryAggregate(PerasRoundNo.ZERO);
      assertEquals(PerasCertAggregator.Status.CERT_CREATED, outcome.status());
    } finally {
      for (Node node : nodes) {
        node.close();
      }
    }

    // >=25% withheld: pools 1 (35%) + 2 (15%) offline ⇒ only pools 0+3 (46%) vote ⇒ no cert.
    List<Node> starved = nodes(tmp.resolve("b"), 2, resolver);
    try {
      Node pool0 = starved.get(0);
      // Rebuild pool0's loop is pool 0; make the second node's loop vote as pool 3 by gossiping
      // a pool-3 forged vote instead (same signing path, honest voter).
      assertTrue(voteRound0(pool0, PerasBoostedBlock.origin()).voted());
      PerasVote pool3Vote =
          PerasVoteVerifier.forgeVoteIfEligible(
                  committee, 3, secretKey(3), PerasRoundNo.ZERO, PerasBoostedBlock.origin())
              .orElseThrow();
      pool0.votes.admit(pool3Vote);
      var outcome = pool0.aggregator.tryAggregate(PerasRoundNo.ZERO);
      assertEquals(PerasCertAggregator.Status.BELOW_QUORUM, outcome.status());
      assertTrue(pool0.certs.cert(PerasRoundNo.ZERO).isEmpty());
      // 40% + 6% = 46% < 77% required (exact rational asserted through the outcome weight).
      assertEquals(PerasRational.of(46, 100), outcome.weight());

      // Cooldown inclusion: two missed rounds (1 and 2) after a round-0 cert would be needed
      // for a cert to exist; here no cert exists at all, so inclusion is driven by the pure
      // rule on a cert seen at round 0 in the surviving scenario. Assert the rule directly:
      PerasCert cert0 =
          PerasCertVerifier.forgeCert(
              List.of(
                  PerasVoteVerifier.forgeVoteIfEligible(
                          committee, 0, secretKey(0), PerasRoundNo.ZERO, PerasBoostedBlock.origin())
                      .orElseThrow(),
                  PerasVoteVerifier.forgeVoteIfEligible(
                          committee, 1, secretKey(1), PerasRoundNo.ZERO, PerasBoostedBlock.origin())
                      .orElseThrow(),
                  PerasVoteVerifier.forgeVoteIfEligible(
                          committee, 2, secretKey(2), PerasRoundNo.ZERO, PerasBoostedBlock.origin())
                      .orElseThrow()));
      var inclusionView =
          new PerasCertInclusion.View(
              PARAMS, new PerasRoundNo(3), cert0, Optional.empty(), Set.of(PerasRoundNo.ZERO));
      assertTrue(
          PerasCertInclusion.needCert(inclusionView)
              instanceof PerasCertInclusion.InclusionDecision.IncludeCert,
          "cooldown-entry inclusion fires (no cert from two rounds ago)");

      // VR-2B exit: Origin on-chain, K=3 ⇒ first recovery round is K-1 = 2, then 5, 8...
      // (R=2 satisfied from round 2 on). Round 4 must still refuse; round 5 must vote.
      var refused =
          pool0.loop.evaluate(
              PerasVotingLoop.Input.of(
                  new PerasRoundNo(4), boosted(360, 5), Optional.empty()));
      assertEquals(
          SkipReason.VOTING_RULES_DENIED,
          ((PerasVotingLoop.VotingOutcome.Skipped) refused).reason());
      var recovered =
          pool0.loop.evaluate(
              PerasVotingLoop.Input.of(
                  new PerasRoundNo(5), boosted(450, 5), Optional.empty()));
      assertTrue(recovered.voted(), "VR-2B recovery at round 5: " + recovered);
    } finally {
      for (Node node : starved) {
        node.close();
      }
    }
  }

  @Test
  void equivocatingPeerIsExcludedAndNeverDoubleCounted(@TempDir Path tmp) throws Exception {
    var committee = committee();
    var resolver = new PerasEpochContextResolver(context(committee));
    List<Node> nodes = nodes(tmp, 1, resolver);
    Node victim = nodes.get(0);
    try {
      assertTrue(voteRound0(victim, PerasBoostedBlock.origin()).voted());
      // Honest pools 1 and 3 vote Origin.
      for (int pool : new int[] {1, 3}) {
        PerasVote vote =
            PerasVoteVerifier.forgeVoteIfEligible(
                    committee, pool, secretKey(pool), PerasRoundNo.ZERO, PerasBoostedBlock.origin())
                .orElseThrow();
        assertEquals(PerasVoteStore.Admission.ADMITTED, victim.votes.admit(vote));
      }
      // Equivocator (pool 2): two different valid votes in round 0.
      PerasBoostedBlock other = boosted(0, 9);
      PerasVote equiv1 =
          PerasVoteVerifier.forgeVoteIfEligible(
                  committee, 2, secretKey(2), PerasRoundNo.ZERO, PerasBoostedBlock.origin())
              .orElseThrow();
      PerasVote equiv2 =
          PerasVoteVerifier.forgeVoteIfEligible(
                  committee, 2, secretKey(2), PerasRoundNo.ZERO, other)
              .orElseThrow();
      assertEquals(PerasVoteStore.Admission.ADMITTED, victim.votes.admit(equiv1));
      assertEquals(PerasVoteStore.Admission.EQUIVOCATION_RECORDED, victim.votes.admit(equiv2));
      assertEquals(1, victim.votes.equivocationCount());

      var outcome = victim.aggregator.tryAggregate(PerasRoundNo.ZERO);
      assertEquals(PerasCertAggregator.Status.CERT_CREATED, outcome.status());
      // Seat 2 excluded entirely: 40 + 35 + 6 = 81% from seats {0,1,3} — counted once each.
      assertEquals(3, outcome.countedSeats());
      assertEquals(
          List.of(0, 1, 3), outcome.cert().orElseThrow().voters().seatIndices());
      assertEquals(PerasRational.of(81, 100), outcome.weight());
    } finally {
      victim.close();
    }
  }

  @Test
  void crashBetweenFsyncAndDiffuseRestoresAndRefusesConflictingVote(@TempDir Path tmp)
      throws Exception {
    var committee = committee();
    var resolver = new PerasEpochContextResolver(context(committee));
    Path dir = tmp.resolve("crashy");
    // The pre-crash node signed + WAL-fsynced its vote, then died before the store insert.
    PerasVote signed =
        PerasVoteVerifier.forgeVoteIfEligible(
                committee, 0, secretKey(0), PerasRoundNo.ZERO, PerasBoostedBlock.origin())
            .orElseThrow();
    try (PerasOwnVoteWal wal = PerasOwnVoteWal.open(dir)) {
      wal.recordOwnVote(poolId(0), signed);
    }
    // Restart: fresh stores, the same WAL directory reopened.
    PerasOwnVoteWal wal = PerasOwnVoteWal.open(dir);
    PerasCertStore certs = PerasCertStore.open(tmp.resolve("crashy-certs"), PARAMS);
    PerasVoteStore votes =
        new PerasVoteStore(
            round -> resolver.resolve(round).resolvedContext().filter(c -> c.contains(round)),
            8, 10_000, 100_000, PerasRoundNo.ZERO);
    PerasMetrics metrics = new PerasMetrics();
    var loop =
        new PerasVotingLoop(
            new PerasVoterCredentials(poolId(0), secretKey(0)),
            PARAMS,
            PerasBootstrapPolicy.fromParams(PARAMS),
            resolver,
            certs,
            votes,
            wal,
            metrics);
    try {
      assertEquals(1, loop.restoreActiveVotes(PerasRoundNo.ZERO), "WAL vote restored to store");
      assertTrue(votes.containsVote(PerasRoundNo.ZERO, 0));

      // Identical re-evaluation (H-6): the WAL vote is already in the store, so this is a
      // DUPLICATE_IDENTICAL replay — honest non-Voted outcome, no fresh voteCast increment,
      // nothing new signed or stored twice.
      var again =
          loop.evaluate(
              PerasVotingLoop.Input.of(
                  PerasRoundNo.ZERO, PerasBoostedBlock.origin(), Optional.empty()));
      assertFalse(again.voted(), "duplicate replay must not report Voted: " + again);
      assertEquals(0, metrics.votesCast());
      assertEquals(1, votes.votesForRound(PerasRoundNo.ZERO).size());

      // Conflicting candidate in the same round: refused, never signed, never diffused.
      var conflict =
          loop.evaluate(
              PerasVotingLoop.Input.of(
                  PerasRoundNo.ZERO, boosted(0, 9), Optional.empty()));
      assertTrue(conflict instanceof PerasVotingLoop.VotingOutcome.EquivocationRefused);
      assertEquals(1, metrics.equivocationGuardTriggeredCount());
      assertEquals(1, votes.votesForRound(PerasRoundNo.ZERO).size());
      assertEquals(signed, votes.votesForRound(PerasRoundNo.ZERO).get(0));

      // Credential rendering never leaks the secret key.
      String rendered = new PerasVoterCredentials(poolId(0), secretKey(0)).toString();
      assertTrue(rendered.contains("REDACTED"));
      assertFalse(rendered.contains(secretKey(0).toString()));
    } finally {
      votes.close();
      certs.close();
      wal.close();
    }
  }

  @Test
  void boostedForkOutweighsLongerUnboostedForkAndUnadoptedBoostNeverSatisfiesVr1b(
      @TempDir Path tmp) throws Exception {
    var committee = committee();
    var resolver = new PerasEpochContextResolver(context(committee));
    List<Node> nodes = nodes(tmp, 1, resolver);
    Node node = nodes.get(0);
    try {
      PerasBoostedBlock forkA = boosted(90, 7);
      PerasBoostedBlock forkB = boosted(90, 8);
      // Build a real cert for fork A at round 1 from pools 0,1,2 (40+35+15 = 90%).
      List<PerasVote> votesA = new ArrayList<>();
      for (int pool : new int[] {0, 1, 2}) {
        votesA.add(
            PerasVoteVerifier.forgeVoteIfEligible(
                    committee, pool, secretKey(pool), new PerasRoundNo(1), forkA)
                .orElseThrow());
      }
      PerasCert certA = PerasCertVerifier.forgeCert(votesA);
      node.certs.addCert(certA, 123L);
      var snapshot = node.certs.weightSnapshot();
      assertEquals(15L, snapshot.weightOf(forkA));
      assertEquals(0L, snapshot.weightOf(forkB));

      // A 3-block unboosted fork B (blockNos 10..12) vs a 2-block boosted fork A (10..11):
      // weighted view prefers A despite B being longer (15 boost > 1 block of length).
      var fragA =
          AnchoredFragmentView.genesisAnchored(
              List.of(
                  new FragmentPoint(80, hash32(1), 10),
                  new FragmentPoint(90, forkA.point().orElseThrow().hash(), 11)),
              new SelectView(11, 90, hash32(3), 0, hash32(4)));
      var fragB =
          AnchoredFragmentView.genesisAnchored(
              List.of(
                  new FragmentPoint(80, hash32(1), 10),
                  new FragmentPoint(85, hash32(5), 11),
                  new FragmentPoint(90, forkB.point().orElseThrow().hash(), 12)),
              new SelectView(12, 90, hash32(3), 0, hash32(4)));
      var viewA = WeightedSelectView.of(snapshot, fragA).orElseThrow();
      var viewB = WeightedSelectView.of(snapshot, fragB).orElseThrow();
      assertTrue(
          viewA.compareTotalWeightTo(viewB) > 0,
          "boosted shorter fork outweighs longer unboosted fork");

      // VR-1B must NOT be vacuously satisfied for a cert whose boosted block was never
      // acquired/adopted (the EB-parking analogue): after pruning past its slot, neither the
      // volatile nor the immutable predicate holds it, so hasCertOnChain is false and the
      // snapshot boost is gone (settled forks keep no boost — length-k immutability intact).
      assertTrue(
          node.certs.hasCertOnChain(new PerasRoundNo(1), (s, h) -> true, (s, h) -> false));
      node.certs.pruneStrictlyBefore(1000);
      assertFalse(
          node.certs.hasCertOnChain(new PerasRoundNo(1), (s, h) -> false, (s, h) -> false),
          "unadopted fork below immTip does not vacuously satisfy VR-1B");
      assertEquals(0L, node.certs.weightSnapshot().weightOf(forkA));
    } finally {
      node.close();
    }
  }

  @Test
  void longRunStoresStayBounded(@TempDir Path tmp) throws Exception {
    var committee = committee();
    var resolver = new PerasEpochContextResolver(context(committee));
    List<Node> nodes = nodes(tmp, 1, resolver);
    Node node = nodes.get(0);
    try {
      int rounds = 35;
      for (long round = 0; round < rounds; round++) {
        PerasRoundNo roundNo = new PerasRoundNo(round);
        PerasBoostedBlock candidate =
            round == 0 ? PerasBoostedBlock.origin() : boosted(round * 90, 7);
        PerasVote vote =
            PerasVoteVerifier.forgeVoteIfEligible(committee, 0, secretKey(0), roundNo, candidate)
                .orElseThrow();
        node.wal.recordOwnVote(poolId(0), vote);
        node.votes.advanceCurrentRound(roundNo);
        node.votes.admit(vote);
        // One cert per round (forged directly; the store judges shape, admission judges crypto).
        node.certs.addCert(
            PerasCertVerifier.forgeCert(List.of(vote)), round * 1_000_000L);
        long immTip = (round + 1) * 90;
        node.votes.gc(roundNo, immTip);
        node.certs.pruneStrictlyBefore(immTip);
        if (round >= 8) {
          node.wal.compact(new PerasRoundNo(round - 8));
        }
        // Bounded at every step: retainedRounds=8 windows in all three stores.
        assertTrue(node.votes.size() <= 10, "vote store bounded at round " + round + ": " + node.votes.size());
        assertTrue(node.certs.size() <= 2, "cert store bounded at round " + round + ": " + node.certs.size());
        assertTrue(node.wal.size() <= 12, "WAL bounded at round " + round + ": " + node.wal.size());
      }
      assertTrue(node.certs.latestCertSeen().isPresent());
      assertEquals(
          new PerasRoundNo(rounds - 1),
          node.certs.latestCertSeen().orElseThrow().cert().roundNo());
    } finally {
      node.close();
    }
  }
}
