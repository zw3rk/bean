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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Nonce;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Wave P5 neon#xhigh remediation regressions (consensus side): C-1 atomic {@code RoundSnapshot} vs
 * the bounded equivocation ring, H-3 WAL re-verification across an epoch-boundary seat
 * reassignment, H-4 duplicate-BLS-key Sybil dedup, H-6 atomic {@code LatestCertSeen} + pre-WAL
 * future-slot refusal, the H-7 non-persistent VRF seat end-to-end path, and L-1/L-2 hygiene.
 */
class PerasRemediationTest {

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

  private static byte[] hash32(int fill) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  private static PerasCommittee committee(long[] stakes, BigInteger[] secrets) {
    Nonce nonce = new Nonce(hash32(0x5A));
    List<PerasWfa.Entry> entries = new ArrayList<>();
    for (int i = 0; i < stakes.length; i++) {
      entries.add(
          new PerasWfa.Entry(poolId(i), BigInteger.valueOf(stakes[i]), BlsVote.publicKey(secrets[i])));
    }
    return PerasCommittee.of(0, nonce, entries, 5);
  }

  private static PerasCommittee committee() {
    BigInteger[] secrets = {secretKey(0), secretKey(1), secretKey(2), secretKey(3), secretKey(4)};
    return committee(STAKES, secrets);
  }

  private static PerasEpochContextResolver.BoundedContext context(PerasCommittee committee) {
    return new PerasEpochContextResolver.BoundedContext(
        0, PerasRoundNo.ZERO, new PerasRoundNo(100_000), committee, 0L, 90L);
  }

  private static PerasVoteStore voteStore(PerasEpochContextResolver resolver) {
    return new PerasVoteStore(
        round -> resolver.resolve(round).resolvedContext().filter(c -> c.contains(round)),
        512, 10_000, 1_000_000, PerasRoundNo.ZERO);
  }

  private static PerasVote forged(
      PerasCommittee committee, int seat, long round, PerasBoostedBlock candidate) {
    return PerasVoteVerifier.forgeVoteIfEligible(
            committee, seat, secretKey(seat), new PerasRoundNo(round), candidate)
        .orElseThrow(() -> new AssertionError("seat " + seat + " not eligible round " + round));
  }

  /** Synthetic (unverified) vote for store-level floods: the store never verifies crypto. */
  private static PerasVote synthetic(long round, int seat, int sigFill) {
    byte[] sig = new byte[48];
    Arrays.fill(sig, (byte) sigFill);
    return new PerasVote(
        new PerasRoundNo(round),
        PerasBoostedBlock.origin(),
        seat,
        PerasVoteEligibilityProof.persistent(),
        sig);
  }

  // ---- C-1: exact equivocated seats survive diagnostic-ring eviction ---------------------------

  @Test
  void c1RoundSnapshotKeepsExactEquivocatedSeatsAfterRingEviction(@TempDir Path tmp)
      throws Exception {
    var resolver = new PerasEpochContextResolver(context(committee()));
    var votes = voteStore(resolver);
    try {
      // Seat 0 equivocates in round 0 (real store semantics; votes need not verify here).
      assertEquals(PerasVoteStore.Admission.ADMITTED, votes.admit(synthetic(0, 0, 1)));
      assertEquals(
          PerasVoteStore.Admission.EQUIVOCATION_RECORDED, votes.admit(synthetic(0, 0, 2)));
      // Flood >256 further equivocations across other rounds/seats: the diagnostic ring
      // (cap 256) must evict the round-0 detail while the exact set keeps seat 0 excluded.
      for (long round = 1; round <= 150; round++) {
        votes.advanceCurrentRound(new PerasRoundNo(round));
        for (int seat : new int[] {5, 6}) {
          votes.admit(synthetic(round, seat, 3));
          votes.admit(synthetic(round, seat, 4));
        }
      }
      assertTrue(
          votes.equivocations().stream().noneMatch(e -> e.roundNo().equals(PerasRoundNo.ZERO)),
          "ring evicted round-0 detail (precondition of the C-1 reproducer)");
      assertEquals(256, votes.equivocations().size());
      var snapshot = votes.roundSnapshot(PerasRoundNo.ZERO);
      assertEquals(
          Set.of(0), snapshot.equivocatedSeats(), "exact set still excludes seat 0 (C-1)");
      assertEquals(1, snapshot.votes().size());
    } finally {
      votes.close();
    }
  }

  @Test
  void c1AggregatorStillExcludesEvictedEquivocatorFromQuorum(@TempDir Path tmp) throws Exception {
    var committee = committee();
    var resolver = new PerasEpochContextResolver(context(committee));
    var votes = voteStore(resolver);
    try (PerasCertStore certs = PerasCertStore.open(tmp.resolve("certs"), PARAMS)) {
      var candidateX = PerasBoostedBlock.origin();
      var candidateY = PerasBoostedBlock.ofPoint(0, hash32(9));
      votes.admit(forged(committee, 0, 0, candidateX));
      // Seat 0 equivocates: second ballot for a conflicting block.
      assertEquals(
          PerasVoteStore.Admission.EQUIVOCATION_RECORDED,
          votes.admit(forged(committee, 0, 0, candidateY)));
      for (int seat : new int[] {1, 2, 3}) {
        votes.admit(forged(committee, seat, 0, candidateX));
      }
      // >256 equivocations elsewhere evict seat 0's detail from the diagnostic ring.
      for (long round = 1; round <= 150; round++) {
        votes.advanceCurrentRound(new PerasRoundNo(round));
        for (int seat : new int[] {5, 6}) {
          votes.admit(synthetic(round, seat, 3));
          votes.admit(synthetic(round, seat, 4));
        }
      }
      votes.advanceCurrentRound(PerasRoundNo.ZERO); // monotonic: stays at 150, window keeps round 0? retained=512 yes
      assertTrue(
          votes.equivocations().stream().noneMatch(e -> e.roundNo().equals(PerasRoundNo.ZERO)));
      var aggregator =
          new PerasCertAggregator(PARAMS, votes, certs, resolver, new PerasMetrics(), () -> 0L, null);
      var outcome = aggregator.tryAggregate(PerasRoundNo.ZERO);
      // Honest seats 1+2+3 = 56% < 77%: with the evicted equivocator counted (40% more)
      // this would falsely reach quorum and forge a cert. It must stay BELOW_QUORUM.
      assertEquals(PerasCertAggregator.Status.BELOW_QUORUM, outcome.status(), outcome.reason());
      assertEquals(3, outcome.countedSeats());
      assertTrue(certs.cert(PerasRoundNo.ZERO).isEmpty());
    } finally {
      votes.close();
    }
  }

  // ---- H-4: duplicate-BLS-key Sybil must not DoS aggregation -----------------------------------

  @Test
  void h4DuplicateBlsKeySeatsDoNotSelfCheckFail(@TempDir Path tmp) throws Exception {
    // Seats 2 and 3 share ONE BLS key (two pools, valid distinct PoPs): both sign with the
    // shared secret. Honest seats 0+1+2 hold 90% >= 77% quorum.
    BigInteger shared = secretKey(2);
    BigInteger[] secrets = {secretKey(0), secretKey(1), shared, shared, secretKey(4)};
    var committee = committee(STAKES, secrets);
    var resolver = new PerasEpochContextResolver(context(committee));
    var votes = voteStore(resolver);
    try (PerasCertStore certs = PerasCertStore.open(tmp.resolve("certs"), PARAMS)) {
      for (int seat : new int[] {0, 1, 2, 3}) {
        var vote =
            PerasVoteVerifier.forgeVoteIfEligible(
                    committee, seat, secrets[seat], PerasRoundNo.ZERO, PerasBoostedBlock.origin())
                .orElseThrow();
        assertEquals(PerasVoteStore.Admission.ADMITTED, votes.admit(vote));
      }
      var aggregator =
          new PerasCertAggregator(PARAMS, votes, certs, resolver, new PerasMetrics(), () -> 0L, null);
      var outcome = aggregator.tryAggregate(PerasRoundNo.ZERO);
      assertEquals(
          PerasCertAggregator.Status.CERT_CREATED,
          outcome.status(),
          "duplicate-key Sybil must not force SELF_CHECK_FAILED: " + outcome.reason());
      var cert = outcome.cert().orElseThrow();
      assertTrue(new PerasCertVerifier(PARAMS).verify(context(committee), cert).valid());
      assertFalse(
          cert.voters().seatIndices().contains(3),
          "later seat sharing the BLS key is excluded deterministically (first seat wins)");
      assertTrue(cert.voters().seatIndices().contains(2));
    } finally {
      votes.close();
    }
  }

  // ---- H-3: stale WAL seat after epoch-boundary reorg must not poison its new owner ------------

  @Test
  void h3StaleWalVoteIsNotReinjectedAfterSeatReassignment(@TempDir Path tmp) throws Exception {
    // Committee A: pool0 (id index 0) holds seat 2 (stake 150), pool1 seat 3 (stake 60).
    // Committee B (after the boundary reorg): pool1 seat 2, pool0 seat 3.
    BigInteger[] secrets = {secretKey(0), secretKey(1), secretKey(2), secretKey(3), secretKey(4)};
    long[] stakesA = {400, 350, 60, 150, 40}; // pool2=60 -> seat3, pool3=150 -> seat2 ... see below
    // Design explicitly by pool: pool0 stake 400 (seat0), pool1 350 (seat1), pool2 60, pool3 150.
    // In A, "P0" := pool3 holds seat 2; in B swap pool2/pool3 stakes so pool2 holds seat 2.
    var committeeA = committee(stakesA, secrets);
    int p0SeatA = committeeA.seatByPoolId(poolId(3)).orElseThrow().index();
    long[] stakesB = {400, 350, 150, 60, 40};
    var committeeB = committee(stakesB, secrets);
    int p0SeatB = committeeB.seatByPoolId(poolId(3)).orElseThrow().index();
    int p1SeatB = committeeB.seatByPoolId(poolId(2)).orElseThrow().index();
    assertEquals(2, p0SeatA, "precondition: P0 seat 2 in committee A");
    assertEquals(3, p0SeatB, "precondition: P0 seat 3 in committee B");
    assertEquals(2, p1SeatB, "precondition: honest P1 now holds seat 2 in committee B");

    var candidate = PerasBoostedBlock.origin();
    var walVote =
        PerasVoteVerifier.forgeVoteIfEligible(
                committeeA, p0SeatA, secrets[3], PerasRoundNo.ZERO, candidate)
            .orElseThrow();
    // The vote verifies under A but NOT under B (seat 2 key differs) — re-injection would poison.
    assertTrue(PerasVoteVerifier.verify(context(committeeA), walVote).valid());
    assertFalse(PerasVoteVerifier.verify(context(committeeB), walVote).valid());

    var wal = PerasOwnVoteWal.open(tmp.resolve("wal"));
    var resolverB = new PerasEpochContextResolver(context(committeeB));
    var votes = voteStore(resolverB);
    try (PerasCertStore certs = PerasCertStore.open(tmp.resolve("certs"), PARAMS)) {
      wal.recordOwnVote(poolId(3), walVote);
      var metrics = new PerasMetrics();
      var loop =
          new PerasVotingLoop(
              new PerasVoterCredentials(poolId(3), secrets[3]),
              PARAMS,
              PerasBootstrapPolicy.fromParams(PARAMS),
              resolverB,
              certs,
              votes,
              wal,
              metrics);
      // restoreActiveVotes must refuse the stale-seat vote (H-3).
      assertEquals(0, loop.restoreActiveVotes(PerasRoundNo.ZERO));
      assertFalse(votes.containsVote(PerasRoundNo.ZERO, 2), "seat 2 must stay empty");
      // evaluate(same candidate) must refuse re-injection too (seat mismatch + verify fails).
      var outcome =
          loop.evaluate(PerasVotingLoop.Input.of(PerasRoundNo.ZERO, candidate, Optional.empty()));
      assertFalse(outcome.voted(), "stale WAL vote must not report Voted: " + outcome);
      assertFalse(votes.containsVote(PerasRoundNo.ZERO, 2));
      // Honest P1's genuine seat-2 vote now admits cleanly — no false equivocation.
      var honest =
          PerasVoteVerifier.forgeVoteIfEligible(
                  committeeB, p1SeatB, secrets[2], PerasRoundNo.ZERO, candidate)
              .orElseThrow();
      assertEquals(PerasVoteStore.Admission.ADMITTED, votes.admit(honest));
      assertEquals(0, votes.equivocationCount());
    } finally {
      votes.close();
      wal.close();
    }
  }

  // ---- R2 L-2/L-3.1: WAL seat poolId check + distinct already-voted skip ------------------------

  @Test
  void l2SharedBlsKeyPoolsSwappingSeatsDoNotInheritEachOthersWalVote(@TempDir Path tmp)
      throws Exception {
    // Pools 2 and 3 SHARE one BLS secret; stakes put pool2 at seat 2, pool3 at seat 3.
    BigInteger shared = secretKey(2);
    BigInteger[] secrets = {secretKey(0), secretKey(1), shared, shared, secretKey(4)};
    var committee = committee(new long[] {400, 350, 150, 60, 40}, secrets);
    int seat2 = committee.seatByPoolId(poolId(2)).orElseThrow().index();
    assertEquals(2, seat2, "precondition: pool2 holds seat 2");
    var candidate = PerasBoostedBlock.origin();
    var seat2Vote =
        PerasVoteVerifier.forgeVoteIfEligible(
                committee, seat2, shared, PerasRoundNo.ZERO, candidate)
            .orElseThrow();
    // Crypto verifies (shared key) — only the poolId check can refuse it for pool3.
    assertTrue(PerasVoteVerifier.verify(context(committee), seat2Vote).valid());

    var wal = PerasOwnVoteWal.open(tmp.resolve("wal"));
    var resolver = new PerasEpochContextResolver(context(committee));
    var votes = voteStore(resolver);
    try (PerasCertStore certs = PerasCertStore.open(tmp.resolve("certs"), PARAMS)) {
      // WAL attributes the seat-2 vote to pool3 (the seat swap misattribution).
      wal.recordOwnVote(poolId(3), seat2Vote);
      var loop =
          new PerasVotingLoop(
              new PerasVoterCredentials(poolId(3), shared),
              PARAMS,
              PerasBootstrapPolicy.fromParams(PARAMS),
              resolver,
              votes,
              wal,
              new PerasMetrics());
      assertEquals(0, loop.restoreActiveVotes(PerasRoundNo.ZERO), "poolId mismatch refuses");
      assertFalse(votes.containsVote(PerasRoundNo.ZERO, seat2));
    } finally {
      votes.close();
      wal.close();
    }
  }

  @Test
  void l31DuplicateWalReplaySkipsAsAlreadyVoted(@TempDir Path tmp) throws Exception {
    var committee = committee();
    var resolver = new PerasEpochContextResolver(context(committee));
    var wal = PerasOwnVoteWal.open(tmp.resolve("wal"));
    var votes = voteStore(resolver);
    try (PerasCertStore certs = PerasCertStore.open(tmp.resolve("certs"), PARAMS)) {
      var metrics = new PerasMetrics();
      var loop =
          new PerasVotingLoop(
              new PerasVoterCredentials(poolId(0), secretKey(0)),
              PARAMS,
              PerasBootstrapPolicy.fromParams(PARAMS),
              resolver,
              votes,
              wal,
              metrics);
      var input =
          PerasVotingLoop.Input.of(PerasRoundNo.ZERO, PerasBoostedBlock.origin(), Optional.empty());
      assertTrue(loop.evaluate(input).voted(), "first evaluation casts");
      var replay = loop.evaluate(input);
      assertFalse(replay.voted());
      var skipped =
          org.junit.jupiter.api.Assertions.assertInstanceOf(
              PerasVotingLoop.VotingOutcome.Skipped.class, replay);
      assertEquals(PerasMetrics.SkipReason.ALREADY_VOTED_IN_ROUND, skipped.reason());
      assertEquals(1, metrics.votingSkippedCount(PerasMetrics.SkipReason.ALREADY_VOTED_IN_ROUND));
      assertEquals(1, metrics.votesCast(), "replay is not a fresh cast");
    } finally {
      votes.close();
      wal.close();
    }
  }

  // ---- H-6: pre-WAL future-slot refusal + atomic LatestCertSeen --------------------------------

  @Test
  void h6FutureSlotCandidateNeverPoisonsOwnWal(@TempDir Path tmp) throws Exception {
    var committee = committee();
    var resolver = new PerasEpochContextResolver(context(committee));
    var wal = PerasOwnVoteWal.open(tmp.resolve("wal"));
    var votes = voteStore(resolver);
    try (PerasCertStore certs = PerasCertStore.open(tmp.resolve("certs"), PARAMS)) {
      var metrics = new PerasMetrics();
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
      // Round 0 starts at slot 0; a candidate at slot 90 is from the future relative to it.
      var future = PerasBoostedBlock.ofPoint(90, hash32(7));
      var outcome =
          loop.evaluate(
              PerasVotingLoop.Input.of(PerasRoundNo.ZERO, future, Optional.empty()));
      assertFalse(outcome.voted(), "future-slot candidate must not vote: " + outcome);
      assertTrue(
          wal.ownVote(PerasRoundNo.ZERO, poolId(0)).isEmpty(),
          "own WAL must stay empty — pre-WAL validation (H-6)");
      assertEquals(0, votes.size());
      assertEquals(0, metrics.votesCast());
      // The same pool can still vote legitimately in the round afterwards (not locked out).
      var ok =
          loop.evaluate(
              PerasVotingLoop.Input.of(
                  PerasRoundNo.ZERO, PerasBoostedBlock.origin(), Optional.empty()));
      assertTrue(ok.voted(), "legitimate vote after refusal: " + ok);
      assertTrue(wal.ownVote(PerasRoundNo.ZERO, poolId(0)).isPresent());
    } finally {
      votes.close();
      wal.close();
    }
  }

  @Test
  void h6VotingUsesCarriedLatestCertSeenNotLiveCertStore(@TempDir Path tmp) throws Exception {
    var committee = committee();
    var resolver = new PerasEpochContextResolver(context(committee));
    var wal = PerasOwnVoteWal.open(tmp.resolve("wal"));
    var votes = voteStore(resolver);
    try (PerasCertStore certs = PerasCertStore.open(tmp.resolve("certs"), PARAMS)) {
      var loop =
          new PerasVotingLoop(
              new PerasVoterCredentials(poolId(0), secretKey(0)),
              PARAMS,
              PerasBootstrapPolicy.fromParams(PARAMS),
              resolver,
              certs,
              votes,
              wal,
              new PerasMetrics());
      // A valid round-0 cert exists ONLY as carried input provenance (cert store empty):
      // VR-1A/1B satisfied by the atomic LatestCertSeen -> vote allowed at round 1.
      var cert0Votes =
          List.of(
              forged(committee, 0, 0, PerasBoostedBlock.origin()),
              forged(committee, 1, 0, PerasBoostedBlock.origin()),
              forged(committee, 2, 0, PerasBoostedBlock.origin()));
      var cert0 = PerasCertVerifier.forgeCert(cert0Votes);
      var candidate1 = PerasBoostedBlock.ofPoint(90, hash32(7));
      var allowed =
          loop.evaluate(
              PerasVotingLoop.Input.withLatestCertSeen(
                  new PerasRoundNo(1),
                  candidate1,
                  Optional.empty(),
                  new PerasVotingRules.LatestCertSeen(cert0, 0L, 0L, true)));
      assertTrue(allowed.voted(), "carried provenance satisfies VR-1: " + allowed);
      // Now the cert store DOES learn cert0, but the caller carries NO provenance (and a
      // late arrival would be VR-1A-invalid anyway): the loop must not pair the live store
      // cert with vacuous provenance — round 2 with Origin-seen provenance is denied here
      // (VR-2B needs curr mod 3 == K-1=2 with no on-chain cert... round2 satisfies VR-2B;
      // use round 3: VR-1A needs prev cert, VR-2B needs curr mod 3 == 2) — denied.
      certs.addCert(cert0, 1L);
      var denied =
          loop.evaluate(
              PerasVotingLoop.Input.of(
                  new PerasRoundNo(3), PerasBoostedBlock.ofPoint(270, hash32(8)), Optional.empty()));
      assertFalse(denied.voted(), "live cert-store cert must not be paired with stale provenance: " + denied);
    } finally {
      votes.close();
      wal.close();
    }
  }

  // ---- H-7: non-persistent VRF seat end-to-end (real BLS VRF + MSM + bitmap) -------------------

  @Test
  void h7NonPersistentSeatVotesAggregatesAndVerifies(@TempDir Path tmp) throws Exception {
    var committee = committee();
    assertFalse(committee.isPersistent(4), "precondition: seat 4 is non-persistent");
    var resolver = new PerasEpochContextResolver(context(committee));
    // Find a round where seat 4 wins local sortition (deterministic search, real BLS VRF).
    long eligibleRound = -1;
    PerasVote pool4Vote = null;
    for (long round = 0; round < 500 && eligibleRound < 0; round++) {
      var forgedVote =
          PerasVoteVerifier.forgeVoteIfEligible(
              committee, 4, secretKey(4), new PerasRoundNo(round), PerasBoostedBlock.origin());
      if (forgedVote.isPresent()) {
        eligibleRound = round;
        pool4Vote = forgedVote.get();
      }
    }
    assertTrue(eligibleRound >= 0, "seat 4 must win sortition in some round < 500");
    var ctx = context(committee);
    var verify = PerasVoteVerifier.verify(ctx, pool4Vote);
    assertTrue(verify.valid(), "non-persistent vote verifies: " + verify.reason());
    assertTrue(verify.numSeats() > 0);
    assertFalse(verify.persistent());
    // Real 48-byte BLS VRF sortition proof, checked independently of the verifier:
    byte[] vrfOutput = pool4Vote.eligibilityProof().vrfOutputOrNull();
    assertEquals(48, vrfOutput.length);
    assertTrue(
        PerasBls.verifyVrf(
            committee.seat(4).orElseThrow().blsPublicKey(),
            pool4Vote.roundNo(),
            committee.epochNonce(),
            vrfOutput),
        "independent BLS VRF verification");

    var wal = PerasOwnVoteWal.open(tmp.resolve("wal"));
    var votes = voteStore(resolver);
    try (PerasCertStore certs = PerasCertStore.open(tmp.resolve("certs"), PARAMS)) {
      var loop =
          new PerasVotingLoop(
              new PerasVoterCredentials(poolId(4), secretKey(4)),
              PARAMS,
              PerasBootstrapPolicy.fromParams(PARAMS),
              resolver,
              certs,
              votes,
              wal,
              new PerasMetrics());
      // Durable-first path: WAL record (as evaluate step 6 does), then loop restore re-injects
      // ONLY after cryptographic re-verification (H-3 happy path).
      wal.recordOwnVote(poolId(4), pool4Vote);
      long round = eligibleRound;
      assertEquals(1, loop.restoreActiveVotes(new PerasRoundNo(round)));
      assertTrue(votes.containsVote(new PerasRoundNo(round), 4));
      // Persistent quorum partners (seats 0,1,2 = 90%) vote the same candidate.
      votes.advanceCurrentRound(new PerasRoundNo(round));
      for (int seat : new int[] {0, 1, 2}) {
        assertEquals(
            PerasVoteStore.Admission.ADMITTED,
            votes.admit(forged(committee, seat, round, PerasBoostedBlock.origin())));
      }
      var aggregator =
          new PerasCertAggregator(PARAMS, votes, certs, resolver, new PerasMetrics(), () -> 0L, null);
      var outcome = aggregator.tryAggregate(new PerasRoundNo(round));
      assertEquals(PerasCertAggregator.Status.CERT_CREATED, outcome.status(), outcome.reason());
      var cert = outcome.cert().orElseThrow();
      // Full verifier: linearized G1/G2 MSM batch VRF verify + aggregate signature + quorum.
      var certResult = new PerasCertVerifier(PARAMS).verify(ctx, cert);
      assertTrue(certResult.valid(), "cert with non-persistent voter verifies: " + certResult.reason());
      assertTrue(cert.voters().seatIndices().contains(4), "seat 4 in canonical voters bitmap");
      // Canonical LSB-first bitmap round-trips the exact seat set.
      assertEquals(Set.of(0, 1, 2, 4), Set.copyOf(cert.voters().seatIndices()));
      assertEquals(cert, PerasCert.decode(cert.encode()));
    } finally {
      votes.close();
      wal.close();
    }
  }

  // ---- L-1: credential hygiene ------------------------------------------------------------------

  @Test
  void l1CredentialsHashFromPoolIdOnlyAndSecretStaysPackagePrivate() throws Exception {
    var a = new PerasVoterCredentials(poolId(0), secretKey(0));
    var samePoolOtherKey = new PerasVoterCredentials(poolId(0), secretKey(1));
    var identical = new PerasVoterCredentials(poolId(0), secretKey(0));
    assertEquals(a.hashCode(), samePoolOtherKey.hashCode(), "hashCode derived from poolId only");
    assertFalse(a.equals(samePoolOtherKey));
    assertEquals(a, identical);
    assertFalse(PerasVoterCredentials.class.isRecord(), "final class, not a record (L-1)");
    // No public blsSecretKey() accessor anywhere on the type.
    assertThrows(
        NoSuchMethodException.class,
        () -> PerasVoterCredentials.class.getMethod("blsSecretKey"));
    // Voting loop exposes poolId() only — no credentials() leak.
    assertThrows(NoSuchMethodException.class, () -> PerasVotingLoop.class.getMethod("credentials"));
    Method poolIdMethod = PerasVotingLoop.class.getMethod("poolId");
    assertTrue(Modifier.isPublic(poolIdMethod.getModifiers()));
    assertTrue(
        Arrays.equals(poolId(0), a.poolId()), "public poolId() returns the defensive copy");
  }

  // ---- L-2: unsigned candidate ordering
  // ----------------------------------------------------------

  @Test
  void l2CandidateOrderIsOriginThenUnsignedSlotThenUnsignedHash() throws Exception {
    Field field = PerasCertAggregator.class.getDeclaredField("CANDIDATE_ORDER");
    field.setAccessible(true);
    @SuppressWarnings("unchecked")
    Comparator<PerasBoostedBlock> order = (Comparator<PerasBoostedBlock>) field.get(null);
    var origin = PerasBoostedBlock.origin();
    var slot5Low = PerasBoostedBlock.ofPoint(5, hash32(1));
    var slot5High = PerasBoostedBlock.ofPoint(5, hash32(2));
    var slotHuge = PerasBoostedBlock.ofPoint(Long.MIN_VALUE, hash32(1)); // unsigned 2^63
    assertTrue(order.compare(origin, slot5Low) < 0, "Origin first");
    assertTrue(order.compare(slot5Low, slotHuge) < 0, "unsigned slot order (2^63 last-ish)");
    assertTrue(order.compare(slot5Low, slot5High) < 0, "unsigned hash order tie-break");
    assertEquals(0, order.compare(slot5Low, PerasBoostedBlock.ofPoint(5, hash32(1))));
  }
}
