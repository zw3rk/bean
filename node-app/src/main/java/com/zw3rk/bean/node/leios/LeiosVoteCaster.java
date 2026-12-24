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
import com.zw3rk.bean.crypto.BytesKey;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.math.BigInteger;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Casts this node's <b>Leios committee votes</b> on the live magic-164 respin wire (participation
 * Level 2). Pinned byte-exact to {@code intersectmbo/ouroboros-consensus@leios-prototype} at the
 * magic-164 respin ({@code LeiosDemoTypes.hs}, PR #2086; see {@code
 * lode/research/leios/respin-wire-2026-07.md}):
 *
 * <ul>
 *   <li><b>Key derivation.</b> The prototype derives a pool's BLS voting key from its <b>pool
 *       id</b> (cold-key hash), <em>not</em> a registered key — {@link
 *       BlsVote#demoVoteSecretKeyFromPoolId}. Use {@link #fromPoolId} so bean votes as that pool
 *       with no extra credential (the cold key <em>is</em> the vote key). The standalone {@code
 *       LeiosVotingKey}/{@code make leios-keygen} is the CIP-0164 end state, not the prototype.
 *   <li><b>Signing.</b> {@code sk · H_DST(message)} in G1 under the IETF POP DST, no
 *       augmentation ({@link BlsVote#signDemoVote}) — the prototype's {@code signDSIGN
 *       leiosSignContext announcingRbHash sk}. The message is {@link #signableMessage}: the raw
 *       32-byte <b>announcing RB header hash</b> under {@code W49} (upstream {@code
 *       Voting.hs:661-667}), the 34-byte CBOR bytes-encoding ({@code 0x58 0x20 ‖
 *       rb_header_hash(32)}) before it. No slot, no EB hash.
 *   <li><b>Wire.</b> a {@link DemoLeiosNotify.Vote} {@code [rb_hash, word16 voter_id, 48-byte G1
 *       sig]} for diffusion over {@code LeiosNotify} (inject into a {@code LeiosRelayStore}).
 * </ul>
 *
 * <p><b>At most one vote per announcing RB.</b> A committee member equivocates if it signs two
 * different votes for the same RB; this caster votes once per {@code rb_hash} (a concurrent dedup
 * set). The surrounding policy — vote only when bean's selected tip IS the announcing RB, inside
 * the {@code [announce+3, announce+7]} window, after the EB closure is acquired — is the caller's
 * ({@code LeiosProducerService} / {@code LeiosVoting.hs} semantics), not this caster's.
 *
 * <p>The {@code voter_id} is this pool's index in the epoch's weight-ascending everyone-votes
 * committee ({@code mkCommitteeEveryoneVotes} over {@code nesPd}) — see {@code
 * LeiosCommittee.select}.
 */
public final class LeiosVoteCaster {

  /** The live wire encodes {@code voter_id} as a CBOR word16 — keep it in range. */
  private static final int MAX_VOTER_ID = 0xFFFF;

  /** The announcing RB header hash is a Blake2b-256 — exactly 32 bytes. */
  private static final int RB_HASH_SIZE = 32;

  private static final long MAINNET_MAGIC = 764824073L;
  private static final long PREPROD_MAGIC = 1L;
  private static final long PREVIEW_MAGIC = 2L;

  private final BigInteger secretKey;
  private final int voterId;

  /**
   * Most recent announcing-RB hashes retained for the at-most-once dedup (ZD185). Old RBs never
   * announce again, and a BLS vote is deterministic (same key, same message, same signature), so
   * an evicted RB re-voted would be a byte-identical duplicate, not an equivocation.
   */
  static final int MAX_VOTED = 65_536;

  private final int maxVoted;

  /** Announcing-RB hashes this caster has already voted for — at most one vote per RB. */
  private final Set<BytesKey> voted =
      Collections.newSetFromMap(
          new LinkedHashMap<BytesKey, Boolean>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<BytesKey, Boolean> eldest) {
              return size() > LeiosVoteCaster.this.maxVoted;
            }
          });

  /**
   * @param secretKey this pool's demo-wire BLS voting secret key — normally {@link
   *     BlsVote#demoVoteSecretKeyFromPoolId} of the pool id (prefer {@link #fromPoolId}).
   * @param voterId this pool's index in the epoch's weight-ascending committee (word16).
   */
  public LeiosVoteCaster(BigInteger secretKey, int voterId) {
    this(secretKey, voterId, MAX_VOTED);
  }

  /** As above with an explicit dedup window (test seam). */
  LeiosVoteCaster(BigInteger secretKey, int voterId, int maxVoted) {
    Objects.requireNonNull(secretKey, "secretKey must not be null");
    if (voterId < 0 || voterId > MAX_VOTER_ID) {
      throw new IllegalArgumentException("voter_id must be a word16 (0.." + MAX_VOTER_ID + ")");
    }
    this.secretKey = secretKey;
    this.voterId = voterId;
    this.maxVoted = Math.max(1, maxVoted);
  }

  /** Whether {@code networkMagic} is a public network (mainnet, preprod, or preview). */
  public static boolean isPublicNetworkMagic(long networkMagic) {
    return networkMagic == MAINNET_MAGIC
        || networkMagic == PREPROD_MAGIC
        || networkMagic == PREVIEW_MAGIC;
  }

  /**
   * Build a caster for the pool whose id (28-byte cold-key hash) is {@code poolId}, deriving the
   * demo-wire vote key exactly as the prototype does. Refused when the Leios/Dijkstra prototype is
   * disabled ({@code !LeiosPrototype.active().atLeast(W42)}).
   */
  public static LeiosVoteCaster fromPoolId(byte[] poolId, int voterId) {
    if (!com.zw3rk.bean.ledger.conway.LeiosPrototype.active()
            .atLeast(com.zw3rk.bean.ledger.conway.LeiosPrototype.W42)) {
      throw new IllegalStateException(
          "demo vote-key derivation from poolId is refused when no Leios generation is"
              + " armed (start with --leios)");
    }
    return new LeiosVoteCaster(BlsVote.demoVoteSecretKeyFromPoolId(poolId), voterId);
  }

  /**
   * Build a caster for {@code poolId} on {@code networkMagic}, refusing public network magics
   * (mainnet {@code 764824073}, preprod {@code 1}, preview {@code 2}) and requiring the
   * Leios/Dijkstra prototype to be enabled.
   */
  public static LeiosVoteCaster fromPoolId(byte[] poolId, int voterId, long networkMagic) {
    if (isPublicNetworkMagic(networkMagic)) {
      throw new IllegalArgumentException(
          "demo vote-key derivation from poolId is refused on public network magic "
              + networkMagic);
    }
    return fromPoolId(poolId, voterId);
  }

  /**
   * Cast a committee vote binding the announcing RB header hash {@code rbHash}, at most once per
   * RB. Returns empty when this caster has already voted for that {@code rbHash} (no equivocation).
   * The returned vote's signature verifies under {@link #publicKey()} via {@link
   * BlsVote#verifyDemoVote}{@code (pk, signableMessage(rbHash), sig)}.
   */
  public Optional<DemoLeiosNotify.Vote> castFor(byte[] rbHash) {
    if (rbHash.length != RB_HASH_SIZE) {
      throw new IllegalArgumentException(
          "announcing_rb_hash must be " + RB_HASH_SIZE + " bytes, got " + rbHash.length);
    }
    if (!markVoted(BytesKey.of(rbHash))) {
      return Optional.empty(); // already voted for this announcing RB — do not equivocate
    }
    byte[] signature = BlsVote.signDemoVote(secretKey, signableMessage(rbHash));
    return Optional.of(new DemoLeiosNotify.Vote(rbHash, voterId, signature));
  }

  /** Number of RBs currently held in the dedup window (test seam). */
  int votedCount() {
    synchronized (voted) {
      return voted.size();
    }
  }

  private boolean markVoted(BytesKey key) {
    synchronized (voted) {
      return voted.add(key);
    }
  }

  /**
   * The signable representation of a vote: the generation's {@link
   * com.zw3rk.bean.consensus.leios.LeiosVoteTally#signableMessage(byte[]) message} — the raw
   * 32-byte announcing-RB hash under {@code W49} (upstream {@code Voting.hs:661-667}), the 34-byte
   * CBOR byte-string encoding ({@code 0x58 0x20 ‖ rb_header_hash(32)}) before it. <b>Not</b> a
   * CBOR array, no slot, no EB hash.
   */
  public static byte[] signableMessage(byte[] rbHash) {
    return com.zw3rk.bean.consensus.leios.LeiosVoteTally.signableMessage(rbHash);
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
