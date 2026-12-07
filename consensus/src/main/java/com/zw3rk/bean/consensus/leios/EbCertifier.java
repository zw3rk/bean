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
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Collects committee votes for one Endorser Block and, once a quorum of stake has signed,
 * aggregates them into a CIP-0164 {@link LeiosCertificate} — the producer-side counterpart to
 * {@link EbCertVerifier} (CIP-0164 §5; ADR-0020). The RB producer that next extends the chain
 * embeds the resulting certificate to anchor the EB.
 *
 * <p>Each accepted vote must target this certifier's {@code (election_id, eb_hash)}, come from a
 * committee member, carry a valid BLS {@code sigma_m} ({@link BlsVote#verifyPersistentVote}, the
 * real Leios scheme with the election id as the augmentation), and be the first vote from that
 * member (a member that signs twice — equivocation — has only its first vote counted). The
 * certificate's {@code aggregated_vote_sig} is the order-independent G1 sum of the accepted {@code
 * sigma_m}.
 *
 * <p><b>Persistent committee (step 2).</b> A {@link LeiosCommittee} member is a Fait-Accompli
 * persistent voter, so this builds the certificate's {@code persistent_voters} list; the
 * non-persistent (sortition) signer set + {@code nonpersistent_voters} map is the step-3 refinement
 * (it needs the per-pool key registry + sortition). Non-persistent votes are not yet accepted.
 *
 * <p><b>Mutable, confined.</b> The vote pool is mutable state; this class is <em>not</em>
 * thread-safe. Use one certifier per in-flight EB on a single virtual thread.
 */
public final class EbCertifier {

  private final LeiosCommittee committee;
  private final List<byte[]> committeePublicKeys;
  private final byte[] electionId;
  private final byte[] ebHash;
  private final long tauNum;
  private final long tauDen;

  /**
   * First accepted {@code sigma_m} per persistent voter_id, ascending so signer order is stable.
   */
  private final TreeMap<Integer, byte[]> sigmaMByVoter = new TreeMap<>();

  public EbCertifier(
      LeiosCommittee committee,
      List<byte[]> committeePublicKeys,
      byte[] electionId,
      byte[] ebHash,
      long tauNum,
      long tauDen) {
    if (committeePublicKeys.size() != committee.size()) {
      throw new IllegalArgumentException("key set size does not match committee size");
    }
    if (tauDen <= 0 || tauNum < 0) {
      throw new IllegalArgumentException("invalid quorum threshold " + tauNum + "/" + tauDen);
    }
    this.committee = committee;
    this.committeePublicKeys = List.copyOf(committeePublicKeys);
    this.electionId = electionId.clone();
    this.ebHash = ebHash.clone();
    this.tauNum = tauNum;
    this.tauDen = tauDen;
  }

  /**
   * Offer a vote. Returns {@code true} if it was accepted (a persistent vote with the right target,
   * a committee member, a valid signature, first from that voter); {@code false} otherwise.
   * Idempotent for a repeated valid vote from the same voter (the first is kept).
   */
  public boolean addVote(LeiosVote vote) {
    if (!(vote instanceof LeiosVote.Persistent p)) {
      return false; // non-persistent (sortition) votes are the step-3 Fait-Accompli refinement
    }
    if (!Arrays.equals(p.electionId(), electionId) || !Arrays.equals(p.ebHash(), ebHash)) {
      return false; // wrong target
    }
    int id = p.persistentVoterId();
    if (id < 0 || id >= committee.size()) {
      return false; // not a committee member
    }
    if (sigmaMByVoter.containsKey(id)) {
      return false; // already have this voter's (first) vote — ignore equivocation/dup
    }
    if (!BlsVote.verifyPersistentVote(
        committeePublicKeys.get(id), electionId, ebHash, p.voteSignature())) {
      return false; // bad signature
    }
    sigmaMByVoter.put(id, p.voteSignature().clone()); // AD150: own copy, as LeiosVoteTally does
    return true;
  }

  /** The committee indices that have contributed an accepted vote, ascending. */
  public List<Integer> signers() {
    return new ArrayList<>(sigmaMByVoter.keySet());
  }

  /** Number of accepted votes collected so far. */
  public int collectedCount() {
    return sigmaMByVoter.size();
  }

  /** Whether the accepted votes' cumulative stake meets the quorum threshold. */
  public boolean hasQuorum() {
    return committee.reachesQuorum(signers(), tauNum, tauDen);
  }

  /**
   * The certificate, present iff a quorum of stake has signed: the persistent signer indices plus
   * the aggregated {@code sigma_m}. It verifies under {@link EbCertVerifier} for the same
   * committee, keys, election id and EB hash. The {@code nonpersistent_voters} map is empty in step
   * 2.
   */
  public Optional<LeiosCertificate> certificate() {
    if (!hasQuorum()) {
      return Optional.empty();
    }
    byte[] aggregate = BlsVote.aggregateSignatures(new ArrayList<>(sigmaMByVoter.values()));
    return Optional.of(new LeiosCertificate(electionId, ebHash, signers(), List.of(), aggregate));
  }
}
