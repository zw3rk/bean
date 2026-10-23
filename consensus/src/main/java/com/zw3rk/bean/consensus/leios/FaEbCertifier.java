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
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate.NonPersistentSigner;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Collects committee votes for one Endorser Block over a {@link LeiosRegistry} and, once a quorum
 * of stake has signed, aggregates them into a <b>mixed</b> Fait-Accompli {@link LeiosCertificate} —
 * the producer-side counterpart to {@link EbCertVerifier#verifyFa} (CIP-0164 §5; {@code
 * cert.rs::gen_cert}). It admits <b>both</b> persistent and non-persistent (sortition) voters, so
 * it complements {@link EbCertifier}, which is persistent-only.
 *
 * <p>Each accepted vote must target this certifier's {@code (election_id, eb_hash)} and carry valid
 * BLS signatures; a member that signs twice has only its first vote counted. A <b>persistent</b>
 * vote contributes its {@code sigma_m} keyed by {@code persistent_voter_id}; a
 * <b>non-persistent</b> vote must additionally name a registered non-persistent candidate pool and
 * win {@link LeiosSortition sortition} on its {@code sigma_eid}, and contributes {@code (sigma_eid,
 * sigma_m)}. The certificate's {@code aggregated_vote_sig} is {@code sigma_tilde_m} — the plain G1
 * sum of <em>every</em> signer's {@code sigma_m}; the per-pool {@code sigma_eid}s are carried so
 * the verifier can rebuild {@code sigma_tilde_eid}.
 *
 * <p><b>Mutable, confined.</b> The vote pool is mutable state; this class is <em>not</em>
 * thread-safe. Use one certifier per in-flight EB on a single virtual thread.
 */
public final class FaEbCertifier {

  private final LeiosRegistry registry;
  private final byte[] electionId;
  private final byte[] ebHash;
  private final long tauNum;
  private final long tauDen;

  /** First accepted {@code sigma_m} per persistent voter id (ascending → stable signer order). */
  private final TreeMap<Integer, byte[]> persistentSigmaM = new TreeMap<>();

  /** First accepted {@code (sigma_eid, sigma_m)} per non-persistent pool, ordered by pool id. */
  private final TreeMap<byte[], byte[][]> nonPersistent = new TreeMap<>(Arrays::compareUnsigned);

  public FaEbCertifier(
      LeiosRegistry registry, byte[] electionId, byte[] ebHash, long tauNum, long tauDen) {
    if (tauDen <= 0 || tauNum < 0) {
      throw new IllegalArgumentException("invalid quorum threshold " + tauNum + "/" + tauDen);
    }
    this.registry = registry;
    this.electionId = electionId.clone();
    this.ebHash = ebHash.clone();
    this.tauNum = tauNum;
    this.tauDen = tauDen;
  }

  /**
   * Offer a vote. Returns {@code true} if accepted (right target, a committee member with valid
   * signatures — and, for a non-persistent vote, a sortition winner — first from that voter). The
   * first valid vote from a voter is kept; later votes from the same voter (equivocation) are
   * ignored.
   */
  public boolean addVote(LeiosVote vote) {
    return switch (vote) {
      case LeiosVote.Persistent p -> addPersistent(p);
      case LeiosVote.NonPersistent np -> addNonPersistent(np);
    };
  }

  private boolean addPersistent(LeiosVote.Persistent p) {
    if (!Arrays.equals(p.electionId(), electionId) || !Arrays.equals(p.ebHash(), ebHash)) {
      return false; // wrong target
    }
    int id = p.persistentVoterId();
    Optional<byte[]> pk = registry.persistentKey(id);
    if (pk.isEmpty()) {
      return false; // not a persistent committee member
    }
    if (persistentSigmaM.containsKey(id)) {
      return false; // already have this voter's first vote
    }
    if (!BlsVote.verifyPersistentVote(pk.get(), electionId, ebHash, p.voteSignature())) {
      return false; // bad signature
    }
    persistentSigmaM.put(id, p.voteSignature());
    return true;
  }

  private boolean addNonPersistent(LeiosVote.NonPersistent np) {
    if (!Arrays.equals(np.electionId(), electionId) || !Arrays.equals(np.ebHash(), ebHash)) {
      return false; // wrong target
    }
    byte[] pool = np.poolId();
    Optional<byte[]> pk = registry.key(pool);
    if (pk.isEmpty()) {
      return false; // unregistered
    }
    Optional<com.zw3rk.bean.consensus.FixedPoint> fraction =
        registry.nonPersistentStakeFraction(pool);
    if (fraction.isEmpty()) {
      return false; // not a non-persistent candidate (persistent / zero-stake / unknown)
    }
    int nonPersistentVoters = registry.committeeSize() - registry.persistentCount();
    if (!LeiosSortition.isEligible(
        nonPersistentVoters, fraction.get(), np.eligibilitySignature())) {
      return false; // did not win sortition
    }
    if (nonPersistent.containsKey(pool)) {
      return false; // already have this pool's first vote
    }
    if (!BlsVote.verifyNonpersistentVote(
        pk.get(), electionId, ebHash, np.eligibilitySignature(), np.voteSignature())) {
      return false; // bad signature(s)
    }
    nonPersistent.put(pool.clone(), new byte[][] {np.eligibilitySignature(), np.voteSignature()});
    return true;
  }

  /** Number of accepted votes (persistent + non-persistent) collected so far. */
  public int collectedCount() {
    return persistentSigmaM.size() + nonPersistent.size();
  }

  /** Cumulative active stake of every accepted signer (the quorum numerator). */
  public long signedStake() {
    long sum = 0;
    for (int id : persistentSigmaM.keySet()) {
      sum = Math.addExact(sum, registry.stake(registry.persistentPool(id).orElseThrow()).orElse(0));
    }
    for (byte[] pool : nonPersistent.keySet()) {
      sum = Math.addExact(sum, registry.stake(pool).orElse(0));
    }
    return sum;
  }

  /**
   * Whether the accepted votes' cumulative stake meets the quorum threshold (stake-based proxy).
   */
  public boolean hasQuorum() {
    return atLeastRatio(signedStake(), registry.totalStake(), tauNum, tauDen);
  }

  /**
   * The mixed certificate, present iff a quorum of stake has signed. It verifies under {@link
   * EbCertVerifier#verifyFa} for the same registry, election id and EB hash. {@code
   * aggregated_vote_sig} = {@code sigma_tilde_m} (the plain sum of every signer's {@code sigma_m});
   * the non-persistent map carries each signer's {@code sigma_eid}.
   */
  public Optional<LeiosCertificate> certificate() {
    if (!hasQuorum()) {
      return Optional.empty();
    }
    List<byte[]> allSigmaM = new ArrayList<>(persistentSigmaM.values());
    List<NonPersistentSigner> npSigners = new ArrayList<>(nonPersistent.size());
    for (var e : nonPersistent.entrySet()) {
      npSigners.add(new NonPersistentSigner(e.getKey(), e.getValue()[0])); // sigma_eid
      allSigmaM.add(e.getValue()[1]); // sigma_m
    }
    byte[] sigmaTildeM = BlsVote.aggregateSignatures(allSigmaM);
    return Optional.of(
        new LeiosCertificate(
            electionId,
            ebHash,
            new ArrayList<>(persistentSigmaM.keySet()),
            npSigners,
            sigmaTildeM));
  }

  private static boolean atLeastRatio(long value, long total, long num, long den) {
    return BigInteger.valueOf(value)
            .multiply(BigInteger.valueOf(den))
            .compareTo(BigInteger.valueOf(total).multiply(BigInteger.valueOf(num)))
        >= 0;
  }
}
