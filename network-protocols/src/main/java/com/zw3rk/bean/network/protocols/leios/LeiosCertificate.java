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
package com.zw3rk.bean.network.protocols.leios;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqObject;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A Leios <b>certificate</b> — the compact proof that an Endorser Block reached committee quorum,
 * pinned to the CIP-0164 Appendix B wire CDDL:
 *
 * <pre>
 * leios_certificate =
 *   [ election_id
 *   , endorser_block_hash   : hash32
 *   , persistent_voters     : [* persistent_voter_id]
 *   , nonpersistent_voters  : {* pool_id => leios_bls_signature}
 *   , aggregated_vote_sig   : leios_bls_signature
 *   ]
 * </pre>
 *
 * <p>It names the <b>persistent</b> committee signers by index, lists the <b>non-persistent</b>
 * signers by {@code pool_id} together with each one's eligibility signature {@code sigma_eid} (kept
 * individual so the verifier can re-check each one's sortition), and carries the single
 * <b>aggregated</b> vote signature {@code aggregated_vote_sig} = Σ {@code sigma_m} over
 * <em>all</em> signers (BLS point addition in G1). A later RB embeds this as its {@code
 * eb_certificate}.
 *
 * <p>Verification (in {@code consensus/leios}) needs the committee + the per-pool registered BLS
 * keys: the aggregated signature must verify under the aggregate signer public key over {@code
 * (election_id, eb_hash)}, every non-persistent {@code sigma_eid} must verify (and pass sortition),
 * and the signers' cumulative stake must meet the quorum threshold {@code τ}. The Fait-Accompli
 * sortition + per-signer checks are pinned in step 3 (see {@code lode/research/leios/bls-vote.md}).
 */
public record LeiosCertificate(
    byte[] electionId,
    byte[] ebHash,
    List<Integer> persistentVoters,
    List<NonPersistentSigner> nonpersistentVoters,
    byte[] aggregatedVoteSig) {

  /** A non-persistent signer in a certificate: its pool key hash and its eligibility signature. */
  public record NonPersistentSigner(byte[] poolId, byte[] eligibilitySignature) {
    public NonPersistentSigner {
      if (poolId.length != LeiosVote.POOL_ID_SIZE) {
        throw new IllegalArgumentException("pool_id must be " + LeiosVote.POOL_ID_SIZE + " bytes");
      }
      if (eligibilitySignature.length != LeiosVote.SIGNATURE_SIZE) {
        throw new IllegalArgumentException(
            "eligibility_signature must be " + LeiosVote.SIGNATURE_SIZE + " bytes");
      }
      poolId = poolId.clone();
      eligibilitySignature = eligibilitySignature.clone();
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] poolId() {
      return poolId;
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] eligibilitySignature() {
      return eligibilitySignature;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof NonPersistentSigner s
          && Arrays.equals(s.poolId, poolId)
          && Arrays.equals(s.eligibilitySignature, eligibilitySignature);
    }

    @Override
    public int hashCode() {
      return 31 * Arrays.hashCode(poolId) + Arrays.hashCode(eligibilitySignature);
    }
  }

  public LeiosCertificate {
    if (electionId.length != LeiosVote.ELECTION_ID_SIZE) {
      throw new IllegalArgumentException(
          "election_id must be " + LeiosVote.ELECTION_ID_SIZE + " bytes");
    }
    LeiosCbor.requireHash32(ebHash, "endorser_block_hash");
    for (int voterId : persistentVoters) {
      if (voterId < 0 || voterId > LeiosVote.MAX_PERSISTENT_VOTER_ID) {
        throw new IllegalArgumentException("persistent_voter_id must be a word16: " + voterId);
      }
    }
    if (aggregatedVoteSig.length != LeiosVote.SIGNATURE_SIZE
        && !isPqVoteListObject(aggregatedVoteSig)) {
      // Context-free shape (gouroboros common.ValidateLeiosSignature): a 48-byte BLS
      // aggregate, or an FN-DSA-512 vote-list object on a PQ network. The gate that
      // decides which form this network accepts is the certificate verifier's.
      throw new IllegalArgumentException(
          "aggregated_vote_sig must be "
              + LeiosVote.SIGNATURE_SIZE
              + " bytes or a post-quantum vote-list object");
    }
    electionId = electionId.clone();
    ebHash = ebHash.clone();
    persistentVoters = List.copyOf(persistentVoters);
    nonpersistentVoters = List.copyOf(nonpersistentVoters);
    aggregatedVoteSig = aggregatedVoteSig.clone();
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] electionId() {
    return electionId;
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] ebHash() {
    return ebHash;
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] aggregatedVoteSig() {
    return aggregatedVoteSig;
  }

  /**
   * Whether {@code sig} is a well-formed FN-DSA-512 vote-list signature object (the PQ
   * certificate body: one FN-DSA-512 signature object per signer, in signer order).
   */
  public static boolean isPqVoteListObject(byte[] sig) {
    try {
      return PqObject.decodeAs(sig, PqObject.Kind.SIGNATURE).alg()
          == PqAlgId.FN_DSA_512_VOTE_LIST;
    } catch (RuntimeException malformed) {
      return false;
    }
  }

  /** Whether this certificate carries the PQ vote-list body rather than a BLS aggregate. */
  public boolean isPqVoteList() {
    return aggregatedVoteSig.length != LeiosVote.SIGNATURE_SIZE;
  }

  /** Encode as the CBOR array form (see class CDDL). */
  public byte[] encode() {
    CborWriter w = new CborWriter();
    encode(w);
    return w.toByteArray();
  }

  /** Encode into an open writer (so the cert can be embedded in an RB body). */
  public void encode(CborWriter w) {
    w.writeArrayHeader(5);
    w.writeBytes(electionId);
    w.writeBytes(ebHash);
    w.writeArrayHeader(persistentVoters.size());
    for (int id : persistentVoters) {
      w.writeUInt(id);
    }
    w.writeMapHeader(nonpersistentVoters.size());
    for (NonPersistentSigner s : nonpersistentVoters) {
      w.writeBytes(s.poolId());
      w.writeBytes(s.eligibilitySignature());
    }
    w.writeBytes(aggregatedVoteSig);
  }

  /** Decode from the CBOR array form. */
  public static LeiosCertificate decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  /** Decode from an open reader (so the cert can be parsed out of an RB body). */
  public static LeiosCertificate decode(CborReader r) {
    long n = r.readArrayHeader();
    if (n != 5) {
      throw new CborException("leios_certificate must have 5 elements, found " + n);
    }
    byte[] eid = bytes(r);
    byte[] eb = bytes(r);
    long pCount = requireDeclaredCount(r.readArrayHeader(), "persistent_voters");
    List<Integer> persistent = new ArrayList<>((int) pCount);
    for (long i = 0; i < pCount; i++) {
      persistent.add(
          LeiosCbor.readBoundedUInt(r, LeiosVote.MAX_PERSISTENT_VOTER_ID, "persistent_voter_id"));
    }
    long npCount = requireDeclaredCount(r.readMapHeader(), "nonpersistent_voters");
    List<NonPersistentSigner> nonpersistent = new ArrayList<>((int) npCount);
    for (long i = 0; i < npCount; i++) {
      byte[] pool = bytes(r);
      byte[] sigEid = bytes(r);
      nonpersistent.add(new NonPersistentSigner(pool, sigEid));
    }
    byte[] aggSig = bytes(r);
    return new LeiosCertificate(eid, eb, persistent, nonpersistent, aggSig);
  }

  private static byte[] bytes(CborReader r) {
    return CborSegments.bytes(r.readByteString());
  }

  /**
   * Gate a <b>peer-declared</b> array/map count <em>before</em> it is used to pre-size a list — the
   * order {@link EndorserBlock#decode} uses. Pre-sizing to the raw count is an allocation bomb from
   * a handful of bytes: a 5-byte CBOR header declaring 2^28 entries allocates a ~2 GB {@code
   * Object[]} on sight (OutOfMemoryError), and a count near 2^31 narrows through {@code (int)} to a
   * <em>negative</em> capacity ({@link IllegalArgumentException}). The ceiling is the shared Leios
   * decoded-list bound — three orders of magnitude above any real committee, so it constrains only
   * an adversary. A negative count is CBOR's indefinite-length marker, which this codec (whose
   * {@link #encode} always emits definite headers) does not accept.
   */
  private static long requireDeclaredCount(long count, String field) {
    if (count < 0 || count > LeiosCbor.MAX_LIST_ITEMS) {
      throw new CborException(
          "leios_certificate "
              + field
              + " count out of range [0,"
              + LeiosCbor.MAX_LIST_ITEMS
              + "]: "
              + count);
    }
    return count;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof LeiosCertificate c
        && Arrays.equals(c.electionId, electionId)
        && Arrays.equals(c.ebHash, ebHash)
        && persistentVoters.equals(c.persistentVoters)
        && nonpersistentVoters.equals(c.nonpersistentVoters)
        && Arrays.equals(c.aggregatedVoteSig, aggregatedVoteSig);
  }

  @Override
  public int hashCode() {
    int h = Arrays.hashCode(electionId);
    h = 31 * h + Arrays.hashCode(ebHash);
    h = 31 * h + persistentVoters.hashCode();
    h = 31 * h + nonpersistentVoters.hashCode();
    return 31 * h + Arrays.hashCode(aggregatedVoteSig);
  }
}
