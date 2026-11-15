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
package com.zw3rk.bean.consensus.leios;

import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The committee-voting policy loop (CIP-0164 §5–6; ADR-0020, T2.4) — the gate around {@link
 * LeiosVoter}. On an EB announcement {@code (announce_slot, eb_hash)} it casts this pool's vote
 * <em>only</em> when all hold:
 *
 * <ul>
 *   <li>this pool is on the epoch's Fait-Accompli {@link LeiosCommittee};
 *   <li>the {@code 3·L_hdr} equivocation-detection window has elapsed, so the whole network has had
 *       time to spot a producer that diffused two EBs for one slot, and the {@code L_vote} deadline
 *       after it has not passed ({@link LeiosParams#withinVoteWindow}; upstream's {@code TooLate});
 *   <li>this loop has not already voted for that EB <em>in that election</em> (at most one vote per
 *       EB per election — a member that signs two votes for one EB in one election equivocates and
 *       would be slashed/ignored; a re-election of the same EB is a different, legitimate vote,
 *       since the signature binds the election id too).
 * </ul>
 *
 * <p>The cryptographic step is {@link LeiosVoter#vote} (a verifiable persistent {@link LeiosVote});
 * data-availability + phase-1 validation of the EB's transactions is the caller's responsibility
 * before invoking this (the caller fetches + validates the EB, then offers it here to vote).
 *
 * <p><b>Mutable, confined.</b> The per-EB dedup set is the only mutable state; it is a concurrent
 * set so the loop is safe to drive from the virtual-thread follow loop. One loop per epoch
 * committee.
 */
public final class LeiosVotingLoop {

  private static final HexFormat HEX = HexFormat.of();

  private final LeiosCommittee committee;
  private final LeiosParams params;

  /**
   * {@code (election_id, eb_hash)} pairs (hex) this loop has already voted for — enforces
   * at-most-one-vote-per-EB <em>within an election</em> (see {@link #dedupKey}).
   */
  private final Set<String> voted = ConcurrentHashMap.newKeySet();

  public LeiosVotingLoop(LeiosCommittee committee, LeiosParams params) {
    this.committee = committee;
    this.params = params;
  }

  /** Whether {@code poolId} is on this epoch's voting committee. */
  public boolean onCommittee(byte[] poolId) {
    return committee.voterIdOrMinusOne(poolId) >= 0;
  }

  /**
   * Cast this pool's committee vote for the EB {@code ebHash} announced at {@code announceSlot}, if
   * the policy permits at the current slot {@code now}. Empty when this pool is not on the
   * committee, the equivocation window has not yet opened, the vote deadline has passed, or this
   * loop already voted for that EB.
   *
   * @param poolId this pool's id (must match the committee's pool ids)
   * @param votingSecretKey this pool's BLS voting secret key
   * @param electionId the election (voting round) id — the BLS signing augmentation
   * @param ebHash the announcing RB header's hash the vote endorses
   * @param announceSlot the slot of the RB that announced this EB
   * @param now the current slot
   */
  public Optional<LeiosVote> maybeVote(
      byte[] poolId,
      BigInteger votingSecretKey,
      byte[] electionId,
      byte[] ebHash,
      long announceSlot,
      long now) {
    // HC63: both ends of the window, as upstream refuses a late cast (TooLate, LeiosVoting.hs at
    // ouroboros-consensus 5cc95f4c :332-334, :373-375) and as the production cast gate does
    // (LeiosProducerService.withinVoteWindow). This used to check only the opening.
    if (!params.withinVoteWindow(announceSlot, now)) {
      return Optional.empty(); // inside the 3·L_hdr equivocation window, or past the deadline
    }
    // One seat lookup for the whole call: the vote below reuses the id instead of looking it up
    // again (a negative id rolls back nothing — the dedup mark is only taken for members).
    int voterId = committee.voterIdOrMinusOne(poolId);
    if (voterId < 0) {
      return Optional.empty(); // not a committee member this epoch
    }
    String key = dedupKey(electionId, ebHash);
    if (!voted.add(key)) {
      return Optional.empty(); // already voted for this EB in this election — do not equivocate
    }
    return LeiosVoter.vote(voterId, votingSecretKey, electionId, ebHash);
  }

  /**
   * The dedup key: the election id AND the EB hash. Keying on {@code ebHash} alone refused a vote
   * for an EB that a later election legitimately re-elected, even though the signature binds both
   * ({@link LeiosVoter#vote} signs over {@code (electionId, ebHash)}) — so two votes for one EB in
   * two elections are two distinct, non-equivocating statements. Within one election the key is
   * unchanged, which is where the at-most-one-vote rule actually bites.
   */
  private static String dedupKey(byte[] electionId, byte[] ebHash) {
    return HEX.formatHex(electionId) + ':' + HEX.formatHex(ebHash);
  }

  /** The number of distinct {@code (election, EB)} pairs this loop has voted for. */
  public int votedCount() {
    return voted.size();
  }
}
