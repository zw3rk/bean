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
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Verifies a Leios {@link LeiosCertificate} against an epoch {@link LeiosCommittee} — the
 * consensus-relevant check that makes a certified Ranking Block valid (CIP-0164 §5; ADR-0020). A
 * certificate is valid iff <em>all</em> hold:
 *
 * <ol>
 *   <li>it claims the expected {@code election_id} and {@code endorser_block_hash};
 *   <li>every persistent signer index is a committee member (bounds);
 *   <li>the signers' cumulative stake meets the quorum threshold {@code τ} of total active stake;
 *   <li>the {@code aggregated_vote_sig} verifies, under the aggregate of the signers' public keys,
 *       over {@code (election_id, eb_hash)} ({@link BlsVote#fastAggregateVerifyLeios} — the real
 *       Leios scheme with the election id as the augmentation).
 * </ol>
 *
 * <p>A failing certificate must cause the RB to be rejected, fail-loud, exactly like a bad KES/VRF
 * header.
 *
 * <p><b>Persistent committee (step 2).</b> This verifies the certificate's {@code
 * persistent_voters} — the Fait-Accompli committee. A certificate carrying {@code
 * nonpersistent_voters} (sortition signers) is conservatively <b>rejected</b> until step 3 wires
 * the per-pool key registry + sortition verification (rather than accept signers it cannot check).
 */
public final class EbCertVerifier {

  private EbCertVerifier() {}

  /** The outcome of verifying a certificate: valid, or invalid with a human-readable reason. */
  public record Result(boolean valid, String reason) {
    static Result ok() {
      return new Result(true, "");
    }

    static Result fail(String reason) {
      return new Result(false, reason);
    }
  }

  /**
   * Verify a certificate.
   *
   * @param committee the epoch committee (selection + quorum source)
   * @param committeePublicKeys the registered BLS public keys, indexed by {@code
   *     persistent_voter_id} (size must equal the committee size)
   * @param certificate the certificate to verify
   * @param ebHash the hash of the announcing RB header the certificate claims to certify
   * @param electionId the election id that binds the votes' signatures
   * @param tauNum the quorum threshold numerator
   * @param tauDen the quorum threshold denominator
   */
  public static Result verify(
      LeiosCommittee committee,
      List<byte[]> committeePublicKeys,
      LeiosCertificate certificate,
      byte[] ebHash,
      byte[] electionId,
      long tauNum,
      long tauDen) {
    if (committeePublicKeys.size() != committee.size()) {
      return Result.fail(
          "key set size "
              + committeePublicKeys.size()
              + " does not match committee size "
              + committee.size());
    }
    if (!Arrays.equals(certificate.electionId(), electionId)) {
      return Result.fail("certificate election_id does not match");
    }
    if (!Arrays.equals(certificate.ebHash(), ebHash)) {
      return Result.fail("certificate endorser_block_hash does not match");
    }
    if (!certificate.nonpersistentVoters().isEmpty()) {
      return Result.fail("non-persistent signers not yet verifiable (Fait-Accompli step 3)");
    }
    List<Integer> signers = certificate.persistentVoters();
    if (signers.isEmpty()) {
      return Result.fail("certificate names no signers");
    }
    if (!committee.allMembers(signers)) {
      return Result.fail("certificate names a non-member signer");
    }
    if (!committee.reachesQuorum(signers, tauNum, tauDen)) {
      return Result.fail(
          "signed stake "
              + committee.signedStake(signers)
              + " below quorum "
              + tauNum
              + "/"
              + tauDen
              + " of "
              + committee.totalActiveStake());
    }
    List<byte[]> signerKeys = new ArrayList<>(signers.size());
    for (int id : signers) {
      signerKeys.add(committeePublicKeys.get(id));
    }
    if (!BlsVote.fastAggregateVerifyLeios(
        signerKeys, electionId, ebHash, certificate.aggregatedVoteSig())) {
      return Result.fail("aggregate BLS signature does not verify");
    }
    return Result.ok();
  }
}
