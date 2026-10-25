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

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import java.math.BigInteger;
import java.util.Optional;

/**
 * Produces this pool's Leios committee vote for an Endorser Block (CIP-0164 §5; ADR-0020, M8.3) —
 * the SPO-side vote-casting logic. A pool may vote only if it is on the epoch's Fait-Accompli
 * committee; its vote BLS-signs the bound {@code slot_no ‖ eb_hash} message under its registered
 * voting key, tagged with its {@code voter_id}.
 *
 * <p>This is the pure cryptographic step. The surrounding policy — only voting after the {@code
 * 3·L_hdr} equivocation window, validating the EB's availability + transactions first, and casting
 * at most one vote per EB — belongs to the higher voting loop (M8.3 wiring, gated on the live
 * pipeline).
 */
public final class LeiosVoter {

  private LeiosVoter() {}

  /**
   * Cast a <b>persistent</b> committee vote for the EB {@code ebHash} in election {@code
   * electionId}, if {@code poolId} is on {@code committee}; otherwise empty (this pool is not on
   * the committee). A {@link LeiosCommittee} member is a Fait-Accompli persistent voter (the
   * top-stake truncated set), so its vote is a {@link LeiosVote.Persistent} carrying only {@code
   * sigma_m}; its {@code persistent_voter_id} is its committee index. (Non-persistent / sortition
   * voting is the step-3 Fait-Accompli refinement.)
   *
   * @param committee the epoch committee
   * @param poolId this pool's identity (must match the committee's pool ids)
   * @param votingSecretKey this pool's registered BLS voting secret key
   * @param electionId the election (voting round) id — the BLS signing augmentation
   * @param ebHash the announcing RB header's hash the vote endorses
   */
  public static Optional<LeiosVote> vote(
      LeiosCommittee committee,
      byte[] poolId,
      BigInteger votingSecretKey,
      byte[] electionId,
      byte[] ebHash) {
    int voterId = committee.voterIdOrMinusOne(poolId);
    if (voterId < 0) {
      return Optional.empty();
    }
    return vote(voterId, votingSecretKey, electionId, ebHash);
  }

  /**
   * As {@link #vote(LeiosCommittee, byte[], BigInteger, byte[], byte[])} for a caller that already
   * resolved the pool's {@code voterId} off the committee (no second seat lookup).
   */
  public static Optional<LeiosVote> vote(
      int voterId, BigInteger votingSecretKey, byte[] electionId, byte[] ebHash) {
    byte[] sigmaM = BlsVote.signVoteMessage(votingSecretKey, electionId, ebHash);
    return Optional.of(new LeiosVote.Persistent(electionId, voterId, ebHash, sigmaM));
  }
}
