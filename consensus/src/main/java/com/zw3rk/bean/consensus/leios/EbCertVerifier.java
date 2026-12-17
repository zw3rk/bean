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

import com.zw3rk.bean.consensus.FixedPoint;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.network.protocols.leios.PqVoteListCert;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Verifies a Leios {@link LeiosCertificate} against an epoch {@link LeiosCommittee} — the
 * consensus-relevant check that makes a certified Ranking Block valid (CIP-0164 §5; ADR-0020). A
 * certificate is valid iff <em>all</em> hold:
 *
 * <ol>
 *   <li>it claims the expected {@code election_id} and {@code endorser_block_hash};
 *   <li>every persistent signer index is a committee member (bounds);
 *   <li>no signer is named twice (the list must be a set — see {@link #DUPLICATE_PERSISTENT});
 *   <li>the signers' cumulative stake meets the quorum threshold {@code τ} of total active stake;
 *   <li>the {@code aggregated_vote_sig} verifies, under the aggregate of the signers' public keys,
 *       over {@code (election_id, eb_hash)} ({@link BlsVote#fastAggregateVerifyLeios} — the real
 *       Leios scheme with the election id as the augmentation).
 * </ol>
 *
 * <p>A failing certificate must cause the RB to be rejected, fail-loud, exactly like a bad KES/VRF
 * header.
 *
 * <p>Two entry points: {@link #verify} takes a {@link LeiosCommittee} and handles the
 * <b>persistent-only</b> committee (it still <b>rejects</b> any {@code nonpersistent_voters}, since
 * a bare committee carries no per-pool keys to check them with). {@link #verifyFa} takes a {@link
 * LeiosRegistry} and handles the full <b>mixed</b> Fait-Accompli committee — persistent
 * <em>and</em> non-persistent (sortition) signers — which is the CIP-0164 §5 path ({@code
 * cert.rs::verify_cert}).
 */
public final class EbCertVerifier {

  private EbCertVerifier() {}

  /**
   * A-HIGH-09 — the certificate's signer set must be a <b>set</b>. {@code persistent_voters} is a
   * CBOR list and {@code LeiosCertificate.decode} imposes no uniqueness, while both the quorum
   * weight ({@link LeiosCommittee#signedStake}) and the BLS aggregate accumulate <em>per
   * element</em> — so one member with stake {@code s < τ·total} could name its own id {@code k}
   * times and submit {@code aggregated_vote_sig = k·σ₁}. The weight would reach {@code k·s} and the
   * pairing check would still hold ({@code e(k·σ₁, g₂) = e(H(m), k·pk)}), letting a SINGLE member
   * forge a quorum certificate. Distinctness is therefore checked before either accumulation.
   */
  private static final String DUPLICATE_PERSISTENT = "certificate names a duplicate signer";

  /** As {@link #DUPLICATE_PERSISTENT}, for the non-persistent leg (one pool named twice). */
  private static final String DUPLICATE_NONPERSISTENT =
      "certificate names a duplicate non-persistent signer";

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
    // One pass over the signers instead of four (allMembers, distinct, reachesQuorum's stake sum,
    // and the message's signedStake): a non-member fails immediately — non-membership still beats
    // DUPLICATE_PERSISTENT exactly as the ordered checks did — repeats only set a flag, and new
    // seats add their stake once.
    int committeeSize = committee.size();
    java.util.BitSet seen = new java.util.BitSet(committeeSize);
    boolean duplicate = false;
    long signedStake = 0;
    for (Integer boxed : signers) {
      if (boxed == null || boxed < 0 || boxed >= committeeSize) {
        return Result.fail("certificate names a non-member signer");
      }
      int id = boxed;
      if (LeiosVoteTally.isKeylessSeatKey(committeePublicKeys.get(id))) {
        // HC65, as LeiosVoteTally.verify: a keyless seat's stake never counts towards τ.
        return Result.fail("certificate names a keyless signer");
      }
      if (seen.get(id)) {
        duplicate = true;
      } else {
        seen.set(id);
        signedStake += committee.memberStake(id);
      }
    }
    if (duplicate) {
      return Result.fail(DUPLICATE_PERSISTENT);
    }
    if (tauDen <= 0 || tauNum < 0) {
      throw new IllegalArgumentException("invalid quorum threshold " + tauNum + "/" + tauDen);
    }
    if (!LeiosCommittee.atLeastRatio(signedStake, committee.totalActiveStake(), tauNum, tauDen)) {
      return Result.fail(
          "signed stake "
              + signedStake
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

  /**
   * Verify a <b>mixed</b> Fait-Accompli certificate against a {@link LeiosRegistry} — the full
   * CIP-0164 §5 path that admits non-persistent (sortition) signers, the reference {@code
   * cert.rs::verify_cert}. A certificate is valid iff <em>all</em> hold:
   *
   * <ol>
   *   <li>it claims the expected {@code election_id} and {@code endorser_block_hash};
   *   <li>no persistent id and no non-persistent pool is named twice ({@link
   *       #DUPLICATE_PERSISTENT});
   *   <li>every persistent signer id resolves to a registered persistent voter;
   *   <li>every non-persistent signer's pool is a registered non-persistent committee candidate
   *       <b>and</b> wins {@link LeiosSortition sortition} on its eligibility signature ({@code
   *       sigma_eid}); a named signer that did not win the lottery is invalid;
   *   <li>the signers' cumulative stake meets the quorum threshold {@code τ} of total active stake;
   *   <li>the BLS aggregate verifies — {@link BlsVote#verifyCertFa} for a mixed committee (the
   *       verifier rebuilds {@code sigma_tilde_eid} from the per-pool {@code sigma_eid}s, so the
   *       certificate carries only {@code sigma_tilde_m} = {@code aggregated_vote_sig}), or {@link
   *       BlsVote#fastAggregateVerifyLeios} ({@code verify_cert_fa_pure}) when there are no
   *       non-persistent signers.
   * </ol>
   *
   * <p><b>Quorum model.</b> The reference's {@code verify_cert} checks only the BLS aggregate; the
   * weight/quorum is a separate consensus computation (seat-based: persistent weight + per-signer
   * {@code voter_check} seats). Until that seat-weight rule is frozen, bean uses a stake-based
   * quorum here (the same proxy {@link LeiosCommittee#reachesQuorum} uses) and gates each
   * non-persistent signer on sortition eligibility as the per-signer validity check.
   *
   * @param registry the epoch committee-key registry (Fait-Accompli split + keys + stake)
   * @param certificate the certificate to verify
   * @param ebHash the announcing RB header hash the certificate claims to certify
   * @param electionId the election id that binds the votes' signatures
   * @param tauNum the quorum threshold numerator
   * @param tauDen the quorum threshold denominator
   */
  public static Result verifyFa(
      LeiosRegistry registry,
      LeiosCertificate certificate,
      byte[] ebHash,
      byte[] electionId,
      long tauNum,
      long tauDen) {
    if (tauDen <= 0 || tauNum < 0) {
      return Result.fail("invalid quorum threshold " + tauNum + "/" + tauDen);
    }
    if (!Arrays.equals(certificate.electionId(), electionId)) {
      return Result.fail("certificate election_id does not match");
    }
    if (!Arrays.equals(certificate.ebHash(), ebHash)) {
      return Result.fail("certificate endorser_block_hash does not match");
    }
    List<Integer> persistent = certificate.persistentVoters();
    List<LeiosCertificate.NonPersistentSigner> nonPersistent = certificate.nonpersistentVoters();
    if (persistent.isEmpty() && nonPersistent.isEmpty()) {
      return Result.fail("certificate names no signers");
    }
    if (!distinct(persistent)) {
      return Result.fail(DUPLICATE_PERSISTENT);
    }
    if (!distinctPools(nonPersistent)) {
      return Result.fail(DUPLICATE_NONPERSISTENT);
    }
    // A pool cannot be counted on both legs: the Fait-Accompli split partitions the registry, so a
    // persistent pool has no nonPersistentStakeFraction and is rejected by the loop below.

    // allPks feeds the message leg (a plain sum, order-independent). signedStake accumulates the
    // quorum weight. Persistent first, then non-persistent, matching the reference's pk ordering.
    List<byte[]> allPks = new ArrayList<>(persistent.size() + nonPersistent.size());
    long signedStake = 0;
    for (int id : persistent) {
      Optional<byte[]> pk = registry.persistentKey(id);
      if (pk.isEmpty()) {
        return Result.fail("persistent signer id " + id + " is not a committee member");
      }
      allPks.add(pk.get());
      // a persistent id always resolves to a registered pool, so the stake is present
      signedStake = Math.addExact(signedStake, registry.persistentStake(id));
    }

    // Non-persistent signers: key + candidate + sortition. nonPersPks/sigmaEids stay aligned (one
    // pass) so verifyCertFa's eligibility leg pairs each sigma_eid with the right transformed key.
    int voters = registry.committeeSize() - registry.persistentCount();
    List<byte[]> nonPersPks = new ArrayList<>(nonPersistent.size());
    List<byte[]> sigmaEids = new ArrayList<>(nonPersistent.size());
    for (LeiosCertificate.NonPersistentSigner s : nonPersistent) {
      Optional<byte[]> pk = registry.key(s.poolId());
      if (pk.isEmpty()) {
        return Result.fail("non-persistent signer pool is not registered");
      }
      Optional<FixedPoint> fraction = registry.nonPersistentStakeFraction(s.poolId());
      if (fraction.isEmpty()) {
        return Result.fail(
            "non-persistent signer pool is not a non-persistent committee candidate");
      }
      if (!LeiosSortition.isEligible(voters, fraction.get(), s.eligibilitySignature())) {
        return Result.fail("non-persistent signer did not win sortition");
      }
      nonPersPks.add(pk.get());
      sigmaEids.add(s.eligibilitySignature());
      allPks.add(pk.get());
      signedStake = Math.addExact(signedStake, registry.stake(s.poolId()).orElse(0));
    }

    if (!LeiosCommittee.atLeastRatio(signedStake, registry.totalStake(), tauNum, tauDen)) {
      return Result.fail(
          "signed stake "
              + signedStake
              + " below quorum "
              + tauNum
              + "/"
              + tauDen
              + " of "
              + registry.totalStake());
    }

    boolean ok =
        nonPersistent.isEmpty()
            ? BlsVote.fastAggregateVerifyLeios(
                allPks, electionId, ebHash, certificate.aggregatedVoteSig())
            : BlsVote.verifyCertFa(
                allPks, nonPersPks, sigmaEids, electionId, ebHash, certificate.aggregatedVoteSig());
    if (!ok) {
      return Result.fail("aggregate BLS signature does not verify");
    }
    return Result.ok();
  }

  /**
   * Verify a post-quantum vote-list certificate: the persistent-only path of {@link
   * #verify} with the BLS aggregate replaced by an FN-DSA-512 vote list ({@link
   * PqVoteListCert}). Each listed signer's FN-DSA-512 signature object (in certificate
   * signer order) must verify under its registered FN-DSA-512 public-key object over
   * {@code electionId ‖ ebHash} — the PQ analogue of the BLS augmentation message.
   * The distinctness, membership and quorum checks are the classical path's, unchanged.
   *
   * <p>Gate: PQ disabled refuses a vote-list body as not-enabled; PQ enabled refuses a
   * BLS-aggregate body as legacy. {@link #verify} remains the classical path untouched.
   *
   * @param committeeFnPublicKeys the registered FN-DSA-512 key objects, indexed by
   *     {@code persistent_voter_id}
   */
  public static Result verifyPqVoteList(
      LeiosCommittee committee,
      List<byte[]> committeeFnPublicKeys,
      LeiosCertificate certificate,
      byte[] electionId,
      byte[] ebHash,
      long tauNum,
      long tauDen,
      PqConfig pqConfig) {
    if (!PqConfig.active(pqConfig)) {
      return certificate.isPqVoteList()
          ? Result.fail(PqConfig.ERR_NOT_ENABLED.getMessage())
          : Result.fail("not a post-quantum vote-list certificate");
    }
    if (!certificate.isPqVoteList()) {
      return Result.fail(
          "certificate carries a classical BLS aggregate: "
              + PqConfig.ERR_LEGACY_REJECTED.getMessage());
    }
    if (committeeFnPublicKeys.size() != committee.size()) {
      return Result.fail(
          "key set size "
              + committeeFnPublicKeys.size()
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
    int committeeSize = committee.size();
    java.util.BitSet seen = new java.util.BitSet(committeeSize);
    boolean duplicate = false;
    long signedStake = 0;
    for (Integer boxed : signers) {
      if (boxed == null || boxed < 0 || boxed >= committeeSize) {
        return Result.fail("certificate names a non-member signer");
      }
      int id = boxed;
      if (seen.get(id)) {
        duplicate = true;
      } else {
        seen.set(id);
        signedStake += committee.memberStake(id);
      }
    }
    if (duplicate) {
      return Result.fail(DUPLICATE_PERSISTENT);
    }
    if (tauDen <= 0 || tauNum < 0) {
      throw new IllegalArgumentException("invalid quorum threshold " + tauNum + "/" + tauDen);
    }
    if (!LeiosCommittee.atLeastRatio(signedStake, committee.totalActiveStake(), tauNum, tauDen)) {
      return Result.fail(
          "signed stake "
              + signedStake
              + " below quorum "
              + tauNum
              + "/"
              + tauDen
              + " of "
              + committee.totalActiveStake());
    }
    List<byte[]> signerKeys = new ArrayList<>(signers.size());
    for (int id : signers) {
      signerKeys.add(committeeFnPublicKeys.get(id));
    }
    byte[] signedMessage = new byte[electionId.length + ebHash.length];
    System.arraycopy(electionId, 0, signedMessage, 0, electionId.length);
    System.arraycopy(ebHash, 0, signedMessage, electionId.length, ebHash.length);
    boolean ok;
    try {
      ok = PqVoteListCert.verify(certificate.aggregatedVoteSig(), signerKeys, signedMessage, pqConfig);
    } catch (IllegalArgumentException gate) {
      return Result.fail(gate.getMessage());
    }
    return ok ? Result.ok() : Result.fail("FN-DSA-512 vote-list signature does not verify");
  }

  /** Whether every named signer id occurs at most once (A-HIGH-09). */
  private static boolean distinct(List<Integer> signerIds) {
    return new HashSet<>(signerIds).size() == signerIds.size();
  }

  /** Whether every named non-persistent signer names a distinct pool (A-HIGH-09). */
  private static boolean distinctPools(List<LeiosCertificate.NonPersistentSigner> signers) {
    Set<ByteBuffer> seen = new HashSet<>();
    for (LeiosCertificate.NonPersistentSigner s : signers) {
      if (!seen.add(ByteBuffer.wrap(s.poolId()))) {
        return false;
      }
    }
    return true;
  }
}
