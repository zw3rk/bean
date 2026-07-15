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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The Musashi-respin per-announcing-RB <b>vote tally</b> — collects {@code [rbHash, voterId,
 * sig48]} committee votes for ONE announcing RB and assembles the real on-chain {@link LeiosCert}
 * {@code [signers_bitfield, 48B aggregate]} once the signers' cumulative normalized weight reaches
 * the certification threshold (τ = 3/4 on the respin net). Mirrors the upstream {@code
 * LeiosVoteState.hs} per-{@code RbHash} {@code PointState} (validate each vote → tally weight →
 * memoize the cert at the threshold) with {@code Cardano.Crypto.Leios}'s {@code
 * aggregateLeiosCert}.
 *
 * <ul>
 *   <li><b>Vote admission</b> ({@link #offer}): the vote must target this tally's {@code rbHash};
 *       its {@code voter_id} must resolve on the committee; its signature must verify under that
 *       seat's key over the 34-byte {@link #preimage} ({@code validateLeiosVote}); one vote per
 *       seat (a duplicate is dropped).
 *   <li><b>Aggregation</b>: the certificate's signature is the plain G1 point-sum of the accepted
 *       48-byte vote signatures (all over the same preimage, so the sum verifies under the summed
 *       keys); the bitfield names the contributing seats MSB-first.
 *   <li><b>Verification</b> ({@link #verify}): exact-length bitfield ({@code MalformedSigners}
 *       reject otherwise), Σ(set-bit voters' stake) ≥ τ·total, then ONE pairing of the aggregate
 *       signature against the set-bit voters' aggregated G2 keys over the same preimage ({@code
 *       verifyLeiosCert}).
 * </ul>
 *
 * <p><b>Mutable, confined.</b> One tally per in-flight announcing RB; not thread-safe — the owner
 * (e.g. {@code LeiosProducerService}'s per-RB context) serializes {@link #offer}. The committee +
 * key list are immutable snapshots taken at construction (an RB is tallied under the committee it
 * was announced under). See {@code lode/research/leios/respin-wire-2026-07.md} §"Certificate".
 */
public final class LeiosVoteTally {

  private final LeiosCommittee committee;
  private final List<byte[]> committeeKeys;
  private final byte[] rbHash;
  private final byte[] preimage;
  private final long tauNum;
  private final long tauDen;

  /** Accepted votes: seat → 48-byte signature, kept sorted so the aggregate is deterministic. */
  private final TreeMap<Integer, byte[]> signatures = new TreeMap<>();

  /**
   * @param committee the epoch committee the announcing RB was observed under
   * @param committeeKeys each member's 96-byte G2 voting key, indexed by {@code voter_id} (the
   *     pool-id-derived demo scheme: {@code BlsVote.publicKey(demoVoteSecretKeyFromPoolId(id))})
   * @param rbHash the announcing RB header hash (32 bytes) this tally collects votes for
   * @param tauNum τ numerator (3 on the respin net)
   * @param tauDen τ denominator (4 on the respin net)
   */
  public LeiosVoteTally(
      LeiosCommittee committee, List<byte[]> committeeKeys, byte[] rbHash, long tauNum,
      long tauDen) {
    if (committeeKeys.size() != committee.size()) {
      throw new IllegalArgumentException(
          "committee keys must be voter-indexed: "
              + committeeKeys.size()
              + " keys for "
              + committee.size()
              + " seats");
    }
    this.committee = committee;
    this.committeeKeys = List.copyOf(committeeKeys);
    this.rbHash = rbHash.clone();
    this.preimage = preimage(rbHash);
    this.tauNum = tauNum;
    this.tauDen = tauDen;
  }

  /**
   * The respin vote/cert BLS preimage: exactly 34 bytes {@code 0x58 0x20 ‖ rb_header_hash(32)} —
   * the CBOR byte-string encoding of the announcing RB header hash ({@code SignableRepresentation
   * RbHash}).
   */
  public static byte[] preimage(byte[] rbHash) {
    if (rbHash.length != 32) {
      throw new IllegalArgumentException(
          "announcing_rb_hash must be 32 bytes, got " + rbHash.length);
    }
    return new CborWriter().writeBytes(rbHash).toByteArray();
  }

  /**
   * Offer a received vote: accepted iff it targets this RB, its seat resolves on the committee,
   * its signature verifies over the 34-byte preimage under that seat's key, and the seat has not
   * voted yet. Invalid votes are dropped (returning {@code false}), never fatal — the upstream
   * receipt rule.
   */
  public boolean offer(DemoLeiosNotify.Vote vote) {
    if (!Arrays.equals(vote.rbHash(), rbHash)) {
      return false; // a vote for a different announcing RB
    }
    int voterId = vote.voterId();
    if (voterId < 0 || voterId >= committee.size()) {
      return false; // SignerNotInCommittee
    }
    if (signatures.containsKey(voterId)) {
      return false; // AlreadyKnown — one vote per seat
    }
    if (!BlsVote.verifyDemoVote(committeeKeys.get(voterId), preimage, vote.signature())) {
      return false; // InvalidSignature
    }
    signatures.put(voterId, vote.signature());
    return true;
  }

  /** Number of accepted votes so far. */
  public int collectedCount() {
    return signatures.size();
  }

  /**
   * WP15 introspection: the accepted seats' cumulative stake as a fraction of total active stake
   * ({@code 0.0 – 1.0}) — how close this tally is to the τ quorum. Not synchronized here; callers
   * must read it under the same monitor that guards {@link #offer} (the producer's per-RB
   * context).
   */
  public double signedWeightFraction() {
    if (signatures.isEmpty() || committee.totalActiveStake() == 0) {
      return 0.0;
    }
    return (double) committee.signedStake(signatures.keySet()) / committee.totalActiveStake();
  }

  /** Whether the accepted seats' cumulative stake weight has reached τ ({@code ≥ τ·total}). */
  public boolean hasQuorum() {
    return !signatures.isEmpty()
        && committee.reachesQuorum(signatures.keySet(), tauNum, tauDen);
  }

  /**
   * The assembled {@code [signers_bitfield, aggregate]} certificate once {@link #hasQuorum};
   * empty before. The aggregate is the plain G1 point-sum of the accepted vote signatures.
   */
  public Optional<LeiosCert> certificate() {
    if (!hasQuorum()) {
      return Optional.empty();
    }
    byte[] bitfield = LeiosCert.bitfield(committee.size(), signatures.keySet());
    byte[] aggregate = BlsVote.aggregateSignatures(new ArrayList<>(signatures.values()));
    return Optional.of(new LeiosCert(bitfield, aggregate));
  }

  /**
   * Verify a respin certificate against a committee (the upstream {@code verifyLeiosCert}): the
   * bitfield must be exactly {@code ⌈N/8⌉} bytes; the set-bit seats' cumulative stake must reach
   * {@code τ·total}; and the aggregate signature must verify — ONE pairing — under the set-bit
   * seats' aggregated G2 keys over the 34-byte preimage of {@code rbHash}. Returns {@code false}
   * (never throws) on any malformed input.
   */
  public static boolean verify(
      LeiosCommittee committee,
      List<byte[]> committeeKeys,
      byte[] rbHash,
      LeiosCert cert,
      long tauNum,
      long tauDen) {
    try {
      if (committeeKeys.size() != committee.size() || !cert.bitfieldSizedFor(committee.size())) {
        return false; // MalformedSigners
      }
      List<Integer> signerIds = cert.voterIds(committee.size());
      if (signerIds.isEmpty() || !committee.reachesQuorum(signerIds, tauNum, tauDen)) {
        return false; // InsufficientWeight
      }
      List<byte[]> signerKeys = new ArrayList<>(signerIds.size());
      for (int id : signerIds) {
        signerKeys.add(committeeKeys.get(id));
      }
      return BlsVote.verifyDemoVote(
          BlsVote.aggregatePublicKeys(signerKeys), preimage(rbHash), cert.aggregatedSignature());
    } catch (RuntimeException malformed) {
      return false; // InvalidSignature / malformed points — reject, never throw
    }
  }
}
