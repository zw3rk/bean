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
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import java.util.ArrayList;
import java.util.List;

/**
 * Verifies a Leios {@link LeiosCertificate} against an epoch {@link LeiosCommittee} — the
 * consensus-relevant check that makes a certified Ranking Block valid (CIP-0164 §5; ADR-0020
 * decision #2). A certificate is valid iff <em>all</em> hold:
 *
 * <ol>
 *   <li>the signer key set is consistent (one registered BLS key per committee member);
 *   <li>every signer named in the bitfield is a committee member (bounds);
 *   <li>the signers' cumulative stake meets the quorum threshold {@code τ} of total active stake;
 *   <li>the aggregated BLS signature verifies, under the aggregate of the signers' public keys,
 *       over the bound message {@code slot_no ‖ eb_hash} ({@link LeiosVote#signingMessage}).
 * </ol>
 *
 * <p>This composes the freeze-independent pieces — {@link LeiosCommittee} (selection + quorum), the
 * {@link BlsVote} scheme (aggregate verify), and {@link LeiosCertificate} (the bitfield) — into the
 * single predicate the follow path uses to accept or reject an RB's {@code eb_certificate}. A
 * failing certificate must cause the RB to be rejected, fail-loud, exactly like a bad KES/VRF
 * header.
 *
 * <p>Pure logic over already-decoded values: no wire byte format is involved, so this is safe to
 * build pre-CDDL-freeze. The only pinned convention is the signing-message preimage (see {@link
 * LeiosVote#signingMessage}).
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
   * @param committeePublicKeys the registered BLS public keys, indexed by {@code voter_id} (size
   *     must equal the committee size)
   * @param certificate the certificate to verify
   * @param ebHash the hash of the endorser block the certificate claims to certify
   * @param slot the slot of the RB that announced that EB (binds the vote message)
   * @param tauNum the quorum threshold numerator
   * @param tauDen the quorum threshold denominator
   */
  public static Result verify(
      LeiosCommittee committee,
      List<byte[]> committeePublicKeys,
      LeiosCertificate certificate,
      byte[] ebHash,
      long slot,
      long tauNum,
      long tauDen) {
    if (committeePublicKeys.size() != committee.size()) {
      return Result.fail(
          "key set size "
              + committeePublicKeys.size()
              + " does not match committee size "
              + committee.size());
    }
    List<Integer> signers = certificate.signerIndices();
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
    byte[] message = LeiosVote.signingMessage(slot, ebHash);
    if (!BlsVote.fastAggregateVerify(signerKeys, message, certificate.aggregateSignature())) {
      return Result.fail("aggregate BLS signature does not verify");
    }
    return Result.ok();
  }
}
