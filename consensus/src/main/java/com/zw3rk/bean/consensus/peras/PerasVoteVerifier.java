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

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Nonce;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * Full verification of a single Peras vote against its epoch committee (upstream {@code
 * implVerifyVote} in {@code Committee/WFALS.hs}, specialized to {@code PerasVote}): the seat must
 * be in range, the eligibility proof must match the seat's persistent status, a non-persistent
 * VRF output must verify under the seat's key for this round and win at least one sortition seat,
 * and the vote signature must verify under the seat's key. Every point is subgroup- and
 * infinity-checked before any pairing (inside {@link PerasBls}).
 *
 * <p>Verification returns a typed {@link VoteResult} and never throws on peer data: an invalid
 * vote is a value, not an exception, so admission paths can drop it without risking node
 * teardown. The forging helpers sit beside verification but are a separate code path (a voter
 * signing its own vote); they never weaken a check by sharing state with verification.
 */
public final class PerasVoteVerifier {

  private PerasVoteVerifier() {}

  /**
   * The typed outcome of verifying one vote.
   *
   * @param valid whether every check passed
   * @param reason {@code ""} when valid, else a machine-stable rejection reason
   * @param seatIndex the vote's seat index
   * @param weight the voter's exact vote weight ({@link PerasRational#ZERO} when invalid)
   * @param persistent whether the seat is persistent
   * @param numSeats sortition seats won (non-persistent valid votes only; else {@code 0})
   */
  public record VoteResult(
      boolean valid, String reason, int seatIndex, PerasRational weight, boolean persistent,
      long numSeats) {

    public VoteResult {
      Objects.requireNonNull(reason, "reason");
      Objects.requireNonNull(weight, "weight");
    }

    static VoteResult invalid(String reason, int seatIndex, boolean persistent) {
      return new VoteResult(false, reason, seatIndex, PerasRational.ZERO, persistent, 0);
    }
  }

  /** Verify {@code vote} against {@code committee} (no round-range check). */
  public static VoteResult verify(PerasCommittee committee, PerasVote vote) {
    Objects.requireNonNull(committee, "committee");
    Objects.requireNonNull(vote, "vote");
    Optional<PerasCommittee.Seat> seat = committee.seat(vote.seatIndex());
    if (seat.isEmpty()) {
      return VoteResult.invalid("seat-out-of-range", vote.seatIndex(), false);
    }
    PerasCommittee.Seat voter = seat.get();
    boolean proofPersistent = vote.eligibilityProof().isPersistent();
    if (voter.persistent() != proofPersistent) {
      return VoteResult.invalid(
          voter.persistent() ? "not-a-non-persistent-member" : "not-a-persistent-member",
          vote.seatIndex(),
          voter.persistent());
    }
    byte[] publicKey = voter.blsPublicKey();
    if (!PerasBls.isValidPublicKey(publicKey)) {
      return VoteResult.invalid("invalid-public-key-point", vote.seatIndex(), voter.persistent());
    }
    if (!PerasBls.isValidSignaturePoint(vote.signature())) {
      return VoteResult.invalid("invalid-signature-point", vote.seatIndex(), voter.persistent());
    }
    // Cheap VRF checks BEFORE either pairing (M-3): a non-persistent vote whose output is not a
    // valid point or wins no sortition seat is refused without paying for two pairings.
    long numSeats = 0;
    byte[] vrfOutput = null;
    if (!voter.persistent()) {
      vrfOutput = vote.eligibilityProof().vrfOutputOrNull();
      if (!PerasBls.isValidSignaturePoint(vrfOutput)) {
        return VoteResult.invalid("invalid-vrf-point", vote.seatIndex(), false);
      }
      numSeats = committee.localSortitionNumSeats(vote.seatIndex(), vrfOutput);
      if (numSeats == 0) {
        return VoteResult.invalid("zero-non-persistent-seats", vote.seatIndex(), false);
      }
    }
    if (!PerasBls.verifyVote(publicKey, vote.roundNo(), vote.boostedBlock(), vote.signature())) {
      return VoteResult.invalid("invalid-vote-signature", vote.seatIndex(), voter.persistent());
    }
    if (voter.persistent()) {
      return new VoteResult(
          true, "", vote.seatIndex(), committee.persistentWeight(vote.seatIndex()), true, 0);
    }
    if (!PerasBls.verifyVrf(publicKey, vote.roundNo(), committee.epochNonce(), vrfOutput)) {
      return VoteResult.invalid("invalid-vrf-signature", vote.seatIndex(), false);
    }
    return new VoteResult(
        true,
        "",
        vote.seatIndex(),
        committee.nonPersistentWeight(vote.seatIndex(), numSeats),
        false,
        numSeats);
  }

  /**
   * Verify {@code vote} against a bounded epoch context: the vote's round must lie in the
   * context's round range (else {@code round-out-of-context}) before any committee check runs.
   */
  public static VoteResult verify(
      PerasEpochContextResolver.BoundedContext context, PerasVote vote) {
    Objects.requireNonNull(context, "context");
    Objects.requireNonNull(vote, "vote");
    if (!context.contains(vote.roundNo())) {
      return VoteResult.invalid("round-out-of-context", vote.seatIndex(), false);
    }
    if (PerasCertVerifier.isBoostedBlockAfterRound(context, vote.roundNo(), vote.boostedBlock())) {
      return VoteResult.invalid("boosted-block-after-round", vote.seatIndex(), false);
    }
    return verify(context.committee(), vote);
  }

  // ---- forging (own-vote path; separate from verification) -----------------------------------------

  /**
   * Forge a vote for {@code seatIndex} under {@code secretKey} (whose public key must be the
   * seat's committee key). A non-persistent seat first evaluates its BLS VRF for this round and
   * must win at least one sortition seat, else the result is empty (the voter simply does not
   * vote this round — upstream {@code implCheckShouldVote} returning {@code Nothing}).
   *
   * @throws IllegalArgumentException when the seat does not exist or the key does not match it
   *     (a programming error on the forging side, never peer data)
   */
  public static Optional<PerasVote> forgeVoteIfEligible(
      PerasCommittee committee,
      int seatIndex,
      BigInteger secretKey,
      PerasRoundNo roundNo,
      PerasBoostedBlock boostedBlock) {
    Objects.requireNonNull(committee, "committee");
    Objects.requireNonNull(secretKey, "secretKey");
    Objects.requireNonNull(roundNo, "roundNo");
    Objects.requireNonNull(boostedBlock, "boostedBlock");
    PerasCommittee.Seat seat =
        committee
            .seat(seatIndex)
            .orElseThrow(() -> new IllegalArgumentException("seat out of range: " + seatIndex));
    if (!Arrays.equals(BlsVote.publicKey(secretKey), seat.blsPublicKey())) {
      throw new IllegalArgumentException("secret key does not match seat " + seatIndex);
    }
    if (seat.persistent()) {
      byte[] signature = PerasBls.signVote(secretKey, roundNo, boostedBlock);
      return Optional.of(
          new PerasVote(
              roundNo,
              boostedBlock,
              seatIndex,
              PerasVoteEligibilityProof.persistent(),
              signature));
    }
    // L-2: evaluate non-persistent VRF sortition BEFORE signing the vote — an ineligible
    // round must not pay for (or produce) a vote signature it will discard.
    Nonce epochNonce = committee.epochNonce();
    byte[] vrfOutput = PerasBls.signVrf(secretKey, roundNo, epochNonce);
    if (committee.localSortitionNumSeats(seatIndex, vrfOutput) == 0) {
      return Optional.empty();
    }
    byte[] signature = PerasBls.signVote(secretKey, roundNo, boostedBlock);
    return Optional.of(
        new PerasVote(
            roundNo,
            boostedBlock,
            seatIndex,
            PerasVoteEligibilityProof.nonPersistent(vrfOutput),
            signature));
  }
}
