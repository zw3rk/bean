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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.consensus.leios.EbCertVerifier;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.network.protocols.leios.PqVoteListCert;
import com.zw3rk.bean.node.pq.PqNodeGate;
import com.zw3rk.bean.node.wallet.PqWalletKeys;
import java.util.ArrayList;
import java.util.List;

/**
 * FN-DSA-512 vote-list certificate assembly behind the {@code pqCrypto.leiosVotes} gate: each
 * persistent signer's FN-DSA-512 signature over {@code electionId ‖ ebHash} (the PQ analogue of
 * the BLS augmentation message), listed in signer order where the BLS aggregate would sit.
 *
 * <p>The assembled {@link LeiosCertificate} verifies with {@link
 * EbCertVerifier#verifyPqVoteList} and its signature body is byte-identical under {@code
 * PqVoteListCertificate} (ledger-dijkstra). Offered votes are deduplicated by signer, mirroring
 * {@link LeiosCertificateAggregator}; the classical BLS aggregator is untouched — this assembler
 * is consulted only while {@link PqNodeGate#pqLeiosVotesEnabled()}.
 */
public final class PqVoteListAssembler {

  private final byte[] electionId;
  private final byte[] ebHash;
  private final List<Integer> signers = new ArrayList<>();
  private final List<byte[]> sigObjects = new ArrayList<>();

  public PqVoteListAssembler(byte[] electionId, byte[] ebHash) {
    this.electionId = electionId.clone();
    this.ebHash = ebHash.clone();
  }

  /** The certifier's signable message: {@code electionId ‖ ebHash}. */
  public byte[] signedMessage() {
    byte[] msg = new byte[electionId.length + ebHash.length];
    System.arraycopy(electionId, 0, msg, 0, electionId.length);
    System.arraycopy(ebHash, 0, msg, electionId.length, ebHash.length);
    return msg;
  }

  /**
   * Sign this assembler's EB with {@code voteKey} (FN-DSA-512) and offer the signature under
   * {@code signerId}. A second offer from the same signer is refused (equivocation guard).
   *
   * @return true when the vote was recorded
   */
  public boolean offer(int signerId, PqWalletKeys.SigSkey voteKey) {
    if (voteKey.alg() != PqAlgId.FN_DSA_512) {
      throw new IllegalArgumentException(
          "Leios vote keys are FN-DSA-512, not " + voteKey.alg().displayName());
    }
    return offerSignature(signerId, voteKey.signObject(signedMessage()));
  }

  /** Offer an already-made FN-DSA-512 signature object under {@code signerId}. */
  public boolean offerSignature(int signerId, byte[] sigObject) {
    if (signers.contains(signerId)) {
      return false;
    }
    signers.add(signerId);
    sigObjects.add(sigObject.clone());
    return true;
  }

  /** The signers recorded so far, in offer order. */
  public List<Integer> signers() {
    return List.copyOf(signers);
  }

  /**
   * Assemble the vote-list certificate: signers and their FN-DSA-512 signature objects in
   * signer order, encoded as one {@code FN-DSA-512-VoteList} object.
   */
  public LeiosCertificate certificate() {
    return new LeiosCertificate(
        electionId, ebHash, List.copyOf(signers), List.of(), PqVoteListCert.encode(sigObjects));
  }

  /**
   * Assemble and verify against {@code committee} / {@code committeeFnPublicKeys} (indexed by
   * persistent voter id) under the boot gate — the exact check the certifying path runs.
   */
  public EbCertVerifier.Result verify(
      LeiosCommittee committee,
      List<byte[]> committeeFnPublicKeys,
      long tauNum,
      long tauDen) {
    return EbCertVerifier.verifyPqVoteList(
        committee, committeeFnPublicKeys, certificate(), electionId, ebHash, tauNum, tauDen,
        PqNodeGate.config());
  }

  public byte[] electionId() {
    return electionId.clone();
  }

  public byte[] ebHash() {
    return ebHash.clone();
  }
}
