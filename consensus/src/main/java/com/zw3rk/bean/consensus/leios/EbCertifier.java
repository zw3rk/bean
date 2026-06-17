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
 * aggregates them into a {@link LeiosCertificate} — the producer-side counterpart to {@link
 * EbCertVerifier} (CIP-0164 §5; ADR-0018). The RB producer that next extends the chain embeds the
 * resulting certificate to anchor the EB.
 *
 * <p>Each accepted vote must target this certifier's {@code (slot, ebHash)}, come from a committee
 * member, carry a valid BLS signature over the bound message, and be the first vote from that
 * member (a member that signs twice — equivocation — has only its first vote counted). Aggregation
 * is commutative point addition, so the certificate is independent of vote-arrival order.
 *
 * <p><b>Mutable, confined.</b> The vote pool is mutable state; this class is <em>not</em>
 * thread-safe. Use one certifier per in-flight EB on a single virtual thread, or guard it
 * externally (CLAUDE.md: confine unavoidable mutable state behind a documented contract). The
 * verification logic is pure and freeze-independent; only the vote signing-message is pinned (see
 * {@link LeiosVote#signingMessage}).
 */
public final class EbCertifier {

  private final LeiosCommittee committee;
  private final List<byte[]> committeePublicKeys;
  private final long slot;
  private final byte[] ebHash;
  private final long tauNum;
  private final long tauDen;
  private final byte[] message;

  /** First accepted signature per voter_id, kept ascending so signer order is deterministic. */
  private final TreeMap<Integer, byte[]> signaturesByVoter = new TreeMap<>();

  public EbCertifier(
      LeiosCommittee committee,
      List<byte[]> committeePublicKeys,
      long slot,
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
    this.slot = slot;
    this.ebHash = ebHash.clone();
    this.tauNum = tauNum;
    this.tauDen = tauDen;
    this.message = LeiosVote.signingMessage(slot, ebHash);
  }

  /**
   * Offer a vote. Returns {@code true} if it was accepted (right target, committee member, valid
   * signature, first from that voter); {@code false} otherwise. Idempotent for a repeated valid
   * vote from the same voter (the first is kept, the rest rejected).
   */
  public boolean addVote(LeiosVote vote) {
    if (vote.slotNo() != slot || !Arrays.equals(vote.ebHash(), ebHash)) {
      return false; // wrong target
    }
    int id = vote.voterId();
    if (id < 0 || id >= committee.size()) {
      return false; // not a committee member
    }
    if (signaturesByVoter.containsKey(id)) {
      return false; // already have this voter's (first) vote — ignore equivocation/dup
    }
    if (!BlsVote.verify(committeePublicKeys.get(id), message, vote.signature())) {
      return false; // bad signature
    }
    signaturesByVoter.put(id, vote.signature());
    return true;
  }

  /** The committee indices that have contributed an accepted vote, ascending. */
  public List<Integer> signers() {
    return new ArrayList<>(signaturesByVoter.keySet());
  }

  /** Number of accepted votes collected so far. */
  public int collectedCount() {
    return signaturesByVoter.size();
  }

  /** Whether the accepted votes' cumulative stake meets the quorum threshold. */
  public boolean hasQuorum() {
    return committee.reachesQuorum(signers(), tauNum, tauDen);
  }

  /**
   * The certificate, present iff a quorum of stake has signed: a bitfield of the signers plus their
   * aggregated BLS signature. The result verifies under {@link EbCertVerifier} for the same
   * committee, keys, EB hash and slot.
   */
  public Optional<LeiosCertificate> certificate() {
    if (!hasQuorum()) {
      return Optional.empty();
    }
    List<byte[]> sigs = new ArrayList<>(signaturesByVoter.values());
    byte[] aggregate = BlsVote.aggregateSignatures(sigs);
    return Optional.of(
        LeiosCertificate.fromSigners(signaturesByVoter.keySet(), committee.size(), aggregate));
  }
}
