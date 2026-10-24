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
import java.lang.foreign.MemorySegment;
import java.util.Arrays;

/**
 * A single Leios committee <b>vote</b>, pinned to the CIP-0164 Appendix B wire CDDL (transcribed in
 * {@code lode/research/leios/bls-vote.md}):
 *
 * <pre>
 * leios_vote          = persistent_vote / non_persistent_vote
 * persistent_vote     = [ 0, election_id, persistent_voter_id, endorser_block_hash, vote_signature ]
 * non_persistent_vote = [ 1, election_id, pool_id, eligibility_signature, endorser_block_hash, vote_signature ]
 * </pre>
 *
 * <p>The leading {@code 0}/{@code 1} is the variant tag. A <b>persistent</b> voter is a member of
 * the epoch's Fait-Accompli committee (the top-stake pools), identified by its 2-byte index; it
 * needs no eligibility proof. A <b>non-persistent</b> voter is chosen by VRF sortition, identified
 * by its 28-byte pool key hash, and carries an {@code eligibility_signature} ({@code sigma_eid})
 * attesting committee membership. Both carry the {@code vote_signature} ({@code sigma_m}).
 *
 * <p>The BLS signatures are the real Leios scheme (implemented by the native crypto module, DST
 * {@code "Leios"}, the {@code election_id} as the hash-to-curve augmentation): {@code sigma_m = sk
 * · H_{"Leios"}(election_id ‖ endorser_block_hash)} and {@code sigma_eid = sk ·
 * H_{"Leios"}(election_id ‖ "")}. The {@code endorser_block_hash} identifies the RB header that
 * announces the EB (CIP-0164), not the EB body.
 */
public sealed interface LeiosVote permits LeiosVote.Persistent, LeiosVote.NonPersistent {

  /** Election identifier (8 bytes) — the voting round; folded into every signature as the aug. */
  byte[] electionId();

  /** The announcing RB header's hash (32 bytes) the vote endorses. */
  byte[] ebHash();

  /** The vote signature {@code sigma_m} (48-byte G1) over {@code (election_id, eb_hash)}. */
  byte[] voteSignature();

  /** Encode into an open writer (so votes can be embedded in a batch). */
  void encode(CborWriter w);

  /** Encode as a standalone CBOR item. */
  default byte[] encode() {
    CborWriter w = new CborWriter(encodedSizeHint());
    encode(w);
    return w.toByteArray();
  }

  /** Pre-sized writer capacity for one standalone vote encoding. */
  default int encodedSizeHint() {
    return this instanceof Persistent ? 104 : 180;
  }

  int ELECTION_ID_SIZE = 8;
  int POOL_ID_SIZE = 28;
  int EB_HASH_SIZE = 32;
  int SIGNATURE_SIZE = 48;
  int MAX_PERSISTENT_VOTER_ID = 0xFFFF;

  /** A persistent committee member's vote: {@code [0, eid, persistent_voter_id, eb, sigma_m]}. */
  record Persistent(byte[] electionId, int persistentVoterId, byte[] ebHash, byte[] voteSignature)
      implements LeiosVote {
    public Persistent {
      electionId = requireSize(electionId, ELECTION_ID_SIZE, "election_id");
      ebHash = requireSize(ebHash, EB_HASH_SIZE, "endorser_block_hash");
      voteSignature = requireSize(voteSignature, SIGNATURE_SIZE, "vote_signature");
      if (persistentVoterId < 0 || persistentVoterId > MAX_PERSISTENT_VOTER_ID) {
        throw new IllegalArgumentException(
            "persistent_voter_id must be a word16: " + persistentVoterId);
      }
    }

    @Override
    public byte[] electionId() {
      return electionId;
    }

    @Override
    public byte[] ebHash() {
      return ebHash;
    }

    @Override
    public byte[] voteSignature() {
      return voteSignature;
    }

    @Override
    public void encode(CborWriter w) {
      w.writeArrayHeader(5);
      w.writeUInt(0);
      w.writeBytes(electionId);
      w.writeUInt(persistentVoterId);
      w.writeBytes(ebHash);
      w.writeBytes(voteSignature);
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Persistent p
          && p.persistentVoterId == persistentVoterId
          && Arrays.equals(p.electionId, electionId)
          && Arrays.equals(p.ebHash, ebHash)
          && Arrays.equals(p.voteSignature, voteSignature);
    }

    @Override
    public int hashCode() {
      int h = persistentVoterId;
      h = 31 * h + Arrays.hashCode(electionId);
      h = 31 * h + Arrays.hashCode(ebHash);
      return 31 * h + Arrays.hashCode(voteSignature);
    }
  }

  /**
   * A non-persistent (sortition) voter's vote: {@code [1, eid, pool_id, eligibility_signature, eb,
   * sigma_m]}.
   */
  record NonPersistent(
      byte[] electionId,
      byte[] poolId,
      byte[] eligibilitySignature,
      byte[] ebHash,
      byte[] voteSignature)
      implements LeiosVote {
    public NonPersistent {
      electionId = requireSize(electionId, ELECTION_ID_SIZE, "election_id");
      poolId = requireSize(poolId, POOL_ID_SIZE, "pool_id");
      eligibilitySignature =
          requireSize(eligibilitySignature, SIGNATURE_SIZE, "eligibility_signature");
      ebHash = requireSize(ebHash, EB_HASH_SIZE, "endorser_block_hash");
      voteSignature = requireSize(voteSignature, SIGNATURE_SIZE, "vote_signature");
    }

    @Override
    public byte[] electionId() {
      return electionId;
    }

    @Override
    public byte[] ebHash() {
      return ebHash;
    }

    @Override
    public byte[] voteSignature() {
      return voteSignature;
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] poolId() {
      return poolId;
    }

    /** The sortition/eligibility signature {@code sigma_eid}. Returns the internal array. */
    @Override
    public byte[] eligibilitySignature() {
      return eligibilitySignature;
    }

    @Override
    public void encode(CborWriter w) {
      w.writeArrayHeader(6);
      w.writeUInt(1);
      w.writeBytes(electionId);
      w.writeBytes(poolId);
      w.writeBytes(eligibilitySignature);
      w.writeBytes(ebHash);
      w.writeBytes(voteSignature);
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof NonPersistent v
          && Arrays.equals(v.electionId, electionId)
          && Arrays.equals(v.poolId, poolId)
          && Arrays.equals(v.eligibilitySignature, eligibilitySignature)
          && Arrays.equals(v.ebHash, ebHash)
          && Arrays.equals(v.voteSignature, voteSignature);
    }

    @Override
    public int hashCode() {
      int h = Arrays.hashCode(electionId);
      h = 31 * h + Arrays.hashCode(poolId);
      h = 31 * h + Arrays.hashCode(eligibilitySignature);
      h = 31 * h + Arrays.hashCode(ebHash);
      return 31 * h + Arrays.hashCode(voteSignature);
    }
  }

  /** Decode a vote from a standalone CBOR item. */
  static LeiosVote decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  /** Decode a vote from an open reader (so votes can be read out of a batch). */
  static LeiosVote decode(CborReader r) {
    long n = r.readArrayHeader();
    long tag = r.readUInt();
    if (tag == 0) {
      if (n != 5) {
        throw new CborException("persistent_vote must have 5 elements, found " + n);
      }
      byte[] eid = readBytes(r);
      int pid = LeiosCbor.readBoundedUInt(r, MAX_PERSISTENT_VOTER_ID, "persistent_voter_id");
      byte[] eb = readBytes(r);
      byte[] sig = readBytes(r);
      return new Persistent(eid, pid, eb, sig);
    } else if (tag == 1) {
      if (n != 6) {
        throw new CborException("non_persistent_vote must have 6 elements, found " + n);
      }
      byte[] eid = readBytes(r);
      byte[] pool = readBytes(r);
      byte[] sigEid = readBytes(r);
      byte[] eb = readBytes(r);
      byte[] sig = readBytes(r);
      return new NonPersistent(eid, pool, sigEid, eb, sig);
    }
    throw new CborException("unknown leios_vote variant tag " + tag);
  }

  private static byte[] readBytes(CborReader r) {
    return CborSegments.bytes(r.readByteString());
  }

  private static byte[] requireSize(byte[] b, int size, String what) {
    if (b.length != size) {
      throw new IllegalArgumentException(what + " must be " + size + " bytes, got " + b.length);
    }
    return b.clone();
  }
}
