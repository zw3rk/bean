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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Casts this node's <b>Leios committee votes</b> on the live magic-164 prototype wire
 * (participation Level 2). Pinned byte-exact to {@code
 * intersectmbo/ouroboros-consensus@leios-prototype} ({@code LeiosDemoTypes.hs}, {@code
 * Shelley/Ledger/Ledger.hs}; see {@code lode/research/leios/testnet-wire.md} §CONFIRMED):
 *
 * <ul>
 *   <li><b>Key derivation.</b> The prototype derives a pool's BLS voting key from its <b>pool
 *       id</b> (cold-key hash), <em>not</em> a registered key — {@link
 *       BlsVote#demoVoteSecretKeyFromPoolId}. Use {@link #fromPoolId} so bean votes as that pool
 *       with no extra credential (the cold key <em>is</em> the vote key). The standalone {@code
 *       LeiosVotingKey}/{@code make leios-keygen} is the CIP-0164 end state, not the prototype.
 *   <li><b>Signing.</b> {@code sk · H_DST(CBOR(slot) ‖ CBOR_bytes(ebHash))} in G1 under the IETF
 *       POP DST, no augmentation ({@link BlsVote#signDemoVote}) — the prototype's {@code signDSIGN
 *       minSigPoPDST point sk}. The signable message is {@link #signableMessage}.
 *   <li><b>Wire.</b> a {@link DemoLeiosNotify.Vote} {@code [slot, eb_hash, word16 voter_id, 48-byte
 *       G1 sig]} for diffusion over {@code LeiosNotify} (inject into a {@code LeiosRelayStore}).
 * </ul>
 *
 * <p><b>At most one vote per EB.</b> A committee member equivocates if it signs two different votes
 * for the same EB; this caster votes once per {@code eb_hash} (a concurrent dedup set).
 *
 * <p><b>Still gated:</b> the {@code voter_id} is this pool's index in the stake-weight-sorted
 * committee ({@code mkCommitteeEveryoneVotes} over {@code nesPd}), which needs the magic-164 stake
 * distribution bean does not yet track — so it is supplied explicitly here. A cast vote is accepted
 * by the live relay iff the derived key matches the committee entry (it does, by construction) and
 * the pool is in {@code nesPd} (i.e. registered with stake).
 */
public final class LeiosVoteCaster {

  /** The live wire encodes {@code voter_id} as a CBOR word16 — keep it in range. */
  private static final int MAX_VOTER_ID = 0xFFFF;

  private final BigInteger secretKey;
  private final int voterId;

  /** Endorser-block hashes (hex) this caster has already voted for — at most one vote per EB. */
  private final Set<String> voted = ConcurrentHashMap.newKeySet();

  /**
   * @param secretKey this pool's demo-wire BLS voting secret key — normally {@link
   *     BlsVote#demoVoteSecretKeyFromPoolId} of the pool id (prefer {@link #fromPoolId}).
   * @param voterId this pool's index in the epoch's stake-weight-sorted committee (word16).
   */
  public LeiosVoteCaster(BigInteger secretKey, int voterId) {
    if (voterId < 0 || voterId > MAX_VOTER_ID) {
      throw new IllegalArgumentException("voter_id must be a word16 (0.." + MAX_VOTER_ID + ")");
    }
    this.secretKey = secretKey;
    this.voterId = voterId;
  }

  /**
   * Build a caster for the pool whose id (cold-key hash, ≤ 32 bytes) is {@code poolId}, deriving
   * the demo-wire vote key exactly as the prototype does. This is the credential-free path: bean
   * votes as that pool using only its public pool id.
   */
  public static LeiosVoteCaster fromPoolId(byte[] poolId, int voterId) {
    return new LeiosVoteCaster(BlsVote.demoVoteSecretKeyFromPoolId(poolId), voterId);
  }

  /**
   * Cast a committee vote for the Endorser Block {@code ebHash} (at {@code slot}), at most once per
   * EB. Returns empty when this caster has already voted for that {@code ebHash} (no equivocation).
   * The returned vote's signature verifies under {@link #publicKey()} via {@link
   * BlsVote#verifyDemoVote}{@code (pk, signableMessage(slot, ebHash), sig)}.
   */
  public Optional<DemoLeiosNotify.Vote> castFor(long slot, byte[] ebHash) {
    if (!voted.add(HexFormat.of().formatHex(ebHash))) {
      return Optional.empty(); // already voted for this EB — do not equivocate
    }
    byte[] signature = BlsVote.signDemoVote(secretKey, signableMessage(slot, ebHash));
    return Optional.of(new DemoLeiosNotify.Vote(slot, ebHash, voterId, signature));
  }

  /**
   * The prototype's signable representation of a vote's point: {@code CBOR(slot) ‖
   * CBOR_bytes(ebHash)} — a flat concatenation of the canonical CBOR uint of the slot and the CBOR
   * byte string of the EB hash (the Haskell {@code getSignableRepresentation = encode slotNo <>
   * encodeBytes ebHash}). <b>Not</b> a CBOR array (no list header) and <b>not</b> a fixed-width
   * slot.
   */
  public static byte[] signableMessage(long slot, byte[] ebHash) {
    return new CborWriter().writeUInt(slot).writeBytes(ebHash).toByteArray();
  }

  /**
   * This pool's BLS voting public key (96-byte compressed G2) — the committee entry it must match.
   */
  public byte[] publicKey() {
    return BlsVote.publicKey(secretKey);
  }

  /** This pool's committee {@code voter_id}. */
  public int voterId() {
    return voterId;
  }
}
