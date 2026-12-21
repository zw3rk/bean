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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * Single-vote and certificate verification end to end over a real committee: persistent and
 * non-persistent votes accept; proof-type mismatches, swapped VRF outputs, zero-sortition-seat
 * proofs, wrong-round/wrong-block aggregate signatures, duplicate seats/keys and sub-quorum
 * certificates all reject with their typed reasons.
 */
final class PerasVoteCertVerifierTest {

  private static PerasVote persistentVote(PerasCommittee committee, int seat, PerasRoundNo round, PerasBoostedBlock boosted) {
    return PerasVoteVerifier.forgeVoteIfEligible(committee, seat, PerasP1TestSupport.secretKey(seat), round, boosted)
        .orElseThrow(() -> new AssertionError("persistent seat " + seat + " must always forge"));
  }

  @Test
  void persistentVoteVerifiesWithStakeWeight() {
    PerasCommittee committee = PerasP1TestSupport.committee();
    PerasVote vote =
        persistentVote(committee, 0, new PerasRoundNo(7), PerasP1TestSupport.boostedBlock());
    PerasVoteVerifier.VoteResult result = PerasVoteVerifier.verify(committee, vote);
    assertTrue(result.valid(), result.reason());
    assertEquals(PerasRational.of(2, 11), result.weight());
    assertTrue(result.persistent());
  }

  @Test
  void nonPersistentVoteVerifiesAndSwappedVrfFails() {
    PerasCommittee committee = PerasP1TestSupport.committee();
    PerasBoostedBlock boosted = PerasP1TestSupport.boostedBlock();
    var forged = PerasP1TestSupport.forgeBothNonPersistent(committee, boosted);
    PerasVoteVerifier.VoteResult result = PerasVoteVerifier.verify(committee, forged.seat3());
    assertTrue(result.valid(), result.reason());
    assertTrue(result.numSeats() > 0);
    assertFalse(result.persistent());

    // Seat 3 presenting seat 4's VRF output (same round): the output is not under seat 3's key.
    PerasVote swapped =
        new PerasVote(
            forged.roundNo(),
            boosted,
            3,
            forged.seat4().eligibilityProof(),
            forged.seat3().signature());
    PerasVoteVerifier.VoteResult swappedResult = PerasVoteVerifier.verify(committee, swapped);
    assertFalse(swappedResult.valid(), "a swapped VRF output must fail");
  }

  @Test
  void proofTypeMismatchAndTamperedSignatureReject() {
    PerasCommittee committee = PerasP1TestSupport.committee();
    PerasRoundNo round = new PerasRoundNo(7);
    // Persistent proof on a non-persistent seat.
    PerasVote mismatched =
        new PerasVote(
            round,
            PerasP1TestSupport.boostedBlock(),
            5,
            PerasVoteEligibilityProof.persistent(),
            PerasBls.signVote(PerasP1TestSupport.secretKey(5), round, PerasP1TestSupport.boostedBlock()));
    assertEquals("not-a-non-persistent-member", PerasVoteVerifier.verify(committee, mismatched).reason());
    // Non-persistent proof on a persistent seat.
    PerasVote mismatched2 =
        new PerasVote(
            round,
            PerasP1TestSupport.boostedBlock(),
            1,
            PerasVoteEligibilityProof.nonPersistent(
                PerasBls.signVrf(PerasP1TestSupport.secretKey(1), round, committee.epochNonce())),
            PerasBls.signVote(PerasP1TestSupport.secretKey(1), round, PerasP1TestSupport.boostedBlock()));
    assertEquals("not-a-persistent-member", PerasVoteVerifier.verify(committee, mismatched2).reason());
    // Another voter's signature under this seat.
    PerasVote tampered =
        new PerasVote(
            round,
            PerasP1TestSupport.boostedBlock(),
            0,
            PerasVoteEligibilityProof.persistent(),
            PerasBls.signVote(PerasP1TestSupport.secretKey(1), round, PerasP1TestSupport.boostedBlock()));
    assertEquals("invalid-vote-signature", PerasVoteVerifier.verify(committee, tampered).reason());
    // Out-of-range seat.
    PerasVote outOfRange =
        new PerasVote(
            round,
            PerasP1TestSupport.boostedBlock(),
            99,
            PerasVoteEligibilityProof.persistent(),
            PerasBls.signVote(PerasP1TestSupport.secretKey(0), round, PerasP1TestSupport.boostedBlock()));
    assertEquals("seat-out-of-range", PerasVoteVerifier.verify(committee, outOfRange).reason());
  }

  @Test
  void zeroSortitionSeatProofRejects() {
    PerasCommittee committee = PerasP1TestSupport.committee();
    PerasBoostedBlock boosted = PerasP1TestSupport.boostedBlock();
    for (long round = 1; round < 10_000; round++) {
      PerasRoundNo roundNo = new PerasRoundNo(round);
      var eligible =
          PerasVoteVerifier.forgeVoteIfEligible(
              committee, 6, PerasP1TestSupport.secretKey(6), roundNo, boosted);
      if (eligible.isEmpty()) {
        byte[] vrf =
            PerasBls.signVrf(PerasP1TestSupport.secretKey(6), roundNo, committee.epochNonce());
        PerasVote vote =
            new PerasVote(
                roundNo,
                boosted,
                6,
                PerasVoteEligibilityProof.nonPersistent(vrf),
                PerasBls.signVote(PerasP1TestSupport.secretKey(6), roundNo, boosted));
        assertEquals(
            "zero-non-persistent-seats", PerasVoteVerifier.verify(committee, vote).reason());
        return;
      }
    }
    throw new AssertionError("expected a round where seat 6 wins no sortition seat");
  }

  @Test
  void boundedContextRejectsRoundsOutsideItsRange() {
    PerasCommittee committee = PerasP1TestSupport.committee();
    PerasEpochContextResolver.BoundedContext context =
        new PerasEpochContextResolver.BoundedContext(
            10, new PerasRoundNo(100), new PerasRoundNo(200), committee);
    PerasVote vote =
        persistentVote(committee, 0, new PerasRoundNo(50), PerasP1TestSupport.boostedBlock());
    assertEquals(
        "round-out-of-context", PerasVoteVerifier.verify(context, vote).reason());
  }

  @Test
  void validCertificateVerifiesThroughCborRoundTrip() {
    PerasCommittee committee = PerasP1TestSupport.committee();
    PerasBoostedBlock boosted = PerasP1TestSupport.boostedBlock();
    var forged = PerasP1TestSupport.forgeBothNonPersistent(committee, boosted);
    List<PerasVote> votes =
        List.of(
            persistentVote(committee, 0, forged.roundNo(), boosted),
            persistentVote(committee, 1, forged.roundNo(), boosted),
            forged.seat3(),
            forged.seat4());
    PerasCert cert = PerasCertVerifier.forgeCert(votes);
    PerasCert decoded = PerasCert.decode(cert.encode());
    assertEquals(cert, decoded);
    // Compact form: the last two set bits (seats 3,4) are the non-persistent voters.
    assertEquals(2, decoded.voters().nonPersistentSigs().size());
    assertEquals(List.of(0, 1, 3, 4), decoded.voters().seatIndices());

    PerasCertVerifier verifier = new PerasCertVerifier(PerasParams.DEFAULT_CONSENSUS);
    PerasCertVerifier.CertResult result = verifier.verify(committee, decoded);
    assertTrue(result.valid(), result.reason());
    assertEquals(List.of(0, 1, 3, 4), result.voterSeats());
    // Weight: (1000+900)/5500 persistent + at least one seat each from seats 3,4
    // (1400/5500 apiece in SPEC_MODEL) = 4700/5500 > 3/4 quorum.
    assertTrue(
        result.totalWeight().numerator().multiply(BigInteger.valueOf(4))
            .compareTo(result.totalWeight().denominator().multiply(BigInteger.valueOf(3)))
            >= 0);
  }

  @Test
  void certificateWithSwappedVrfProofsFailsBatchVerification() {
    PerasCommittee committee = PerasP1TestSupport.committee();
    PerasBoostedBlock boosted = PerasP1TestSupport.boostedBlock();
    var forged = PerasP1TestSupport.forgeBothNonPersistent(committee, boosted);
    PerasCert honest =
        PerasCertVerifier.forgeCert(
            List.of(
                persistentVote(committee, 0, forged.roundNo(), boosted),
                forged.seat3(),
                forged.seat4()));
    Map<Integer, PerasVoteEligibilityProof> swapped = new TreeMap<>();
    swapped.put(0, PerasVoteEligibilityProof.persistent());
    swapped.put(3, forged.seat4().eligibilityProof());
    swapped.put(4, forged.seat3().eligibilityProof());
    PerasCert tampered =
        new PerasCert(
            honest.roundNo(), boosted, new PerasCertVoters(swapped), honest.signature());
    PerasCertVerifier verifier = new PerasCertVerifier(PerasParams.DEFAULT_CONSENSUS);
    PerasCertVerifier.CertResult result = verifier.verify(committee, tampered);
    assertFalse(result.valid(), "swapping VRF proofs between voters must fail: " + result.reason());
    // Directly: the linearized batch itself must reject the swapped outputs.
    assertFalse(
        PerasBls.batchVerifyVrf(
            List.of(committee.seat(3).get().blsPublicKey(), committee.seat(4).get().blsPublicKey()),
            forged.roundNo(),
            committee.epochNonce(),
            List.of(
                forged.seat4().eligibilityProof().vrfOutputOrNull(),
                forged.seat3().eligibilityProof().vrfOutputOrNull()),
            PerasCertVerifier.vrfBatchTranscript(committee, honest)));
  }

  @Test
  void certificateRejectsWrongRoundSignatureSubQuorumAndOutOfRangeSeats() {
    PerasCommittee committee = PerasP1TestSupport.committee();
    PerasBoostedBlock boosted = PerasP1TestSupport.boostedBlock();
    PerasCertVerifier verifier = new PerasCertVerifier(PerasParams.DEFAULT_CONSENSUS);

    // Aggregate signature made for a different round.
    PerasVote vote = persistentVote(committee, 0, new PerasRoundNo(7), boosted);
    PerasVote otherRoundVote =
        persistentVote(committee, 0, new PerasRoundNo(8), boosted);
    PerasCert wrongRound =
        new PerasCert(
            new PerasRoundNo(7),
            boosted,
            new PerasCertVoters(Map.of(0, PerasVoteEligibilityProof.persistent())),
            otherRoundVote.signature());
    assertEquals("invalid-aggregate-signature", verifier.verify(committee, wrongRound).reason());

    // Cryptographically valid but far below the 3/4 quorum.
    PerasCert subQuorum = PerasCertVerifier.forgeCert(List.of(vote));
    assertEquals("quorum-not-met", verifier.verify(committee, subQuorum).reason());

    // Bitmap reaching past the committee.
    PerasCert outOfRange =
        new PerasCert(
            new PerasRoundNo(7),
            boosted,
            new PerasCertVoters(Map.of(99, PerasVoteEligibilityProof.persistent())),
            vote.signature());
    assertEquals(
        "bitmap-maxix-out-of-committee", verifier.verify(committee, outOfRange).reason());

    // Non-persistent seat claiming a persistent proof inside a certificate.
    PerasCert proofMismatch =
        new PerasCert(
            new PerasRoundNo(7),
            boosted,
            new PerasCertVoters(Map.of(5, PerasVoteEligibilityProof.persistent())),
            vote.signature());
    assertEquals(
        "not-a-non-persistent-member", verifier.verify(committee, proofMismatch).reason());
  }

  @Test
  void forgeCertRejectsDuplicateSeatsAndMixedTargets() {
    PerasCommittee committee = PerasP1TestSupport.committee();
    PerasRoundNo round = new PerasRoundNo(7);
    PerasVote vote = persistentVote(committee, 0, round, PerasP1TestSupport.boostedBlock());
    assertThrows(IllegalArgumentException.class, () -> PerasCertVerifier.forgeCert(List.of(vote, vote)));
    PerasVote otherBlock =
        persistentVote(committee, 1, round, PerasBoostedBlock.origin());
    assertThrows(
        IllegalArgumentException.class, () -> PerasCertVerifier.forgeCert(List.of(vote, otherBlock)));
    assertThrows(IllegalArgumentException.class, () -> PerasCertVerifier.forgeCert(List.of()));
  }

  @Test
  void certificateWithDuplicateVoterKeysRejects() {
    // Two pools registered with the same BLS key: a certificate counting both seats must fail,
    // even though both votes are individually valid under that key (rogue-key defence in depth).
    byte[] sharedKey = PerasP1TestSupport.publicKey(0);
    List<PerasWfa.Entry> entries =
        List.of(
            new PerasWfa.Entry(
                PerasP1TestSupport.poolId(0), BigInteger.valueOf(1000), sharedKey),
            new PerasWfa.Entry(
                PerasP1TestSupport.poolId(1), BigInteger.valueOf(900), sharedKey),
            new PerasWfa.Entry(
                PerasP1TestSupport.poolId(2),
                BigInteger.valueOf(800),
                PerasP1TestSupport.publicKey(2)),
            new PerasWfa.Entry(
                PerasP1TestSupport.poolId(3),
                BigInteger.valueOf(700),
                PerasP1TestSupport.publicKey(3)),
            new PerasWfa.Entry(
                PerasP1TestSupport.poolId(4),
                BigInteger.valueOf(600),
                PerasP1TestSupport.publicKey(4)));
    PerasCommittee committee =
        PerasCommittee.of(10, PerasP1TestSupport.epochNonce(), entries, 5);
    PerasRoundNo round = new PerasRoundNo(7);
    PerasBoostedBlock boosted = PerasP1TestSupport.boostedBlock();
    // Seats 0 and 1 are the top stakes; forge with the shared key for both.
    PerasVote vote0 =
        PerasVoteVerifier.forgeVoteIfEligible(
                committee, 0, PerasP1TestSupport.secretKey(0), round, boosted)
            .orElseThrow();
    PerasVote vote1 =
        PerasVoteVerifier.forgeVoteIfEligible(
                committee, 1, PerasP1TestSupport.secretKey(0), round, boosted)
            .orElseThrow();
    PerasCert cert = PerasCertVerifier.forgeCert(List.of(vote0, vote1));
    // Low quorum so the rejection below is specifically the duplicate key, not quorum.
    PerasParams lowQuorum =
        new PerasParams(
            487, 1928, 90, 487, 30, new PerasWeight(15),
            PerasRational.of(1, 100), PerasRational.of(2, 100), 5);
    assertEquals(
        "duplicate-voter-key",
        new PerasCertVerifier(lowQuorum).verify(committee, cert).reason());
    // Sanity: the key really is the shared one BlsVote derives.
    assertArrayEquals(sharedKey, BlsVote.publicKey(PerasP1TestSupport.secretKey(0)));
  }
}
