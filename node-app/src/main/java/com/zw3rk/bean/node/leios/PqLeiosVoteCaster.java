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

import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.network.protocols.leios.PqLeiosVotes;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.node.pq.PqNodeGate;
import com.zw3rk.bean.node.wallet.PqWalletKeys;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * FN-DSA-512 Leios voting behind the {@code pqCrypto.leiosVotes} gate — the PQ counterpart of
 * {@link LeiosVoteCaster}. Active only while {@link PqNodeGate#pqLeiosVotesEnabled()} (PQ
 * enabled and {@code leiosVotes == "fn-dsa-512"}); on every classical network (including
 * Musashi) the BLS caster remains the only path and this class is never consulted.
 *
 * <p>A PQ vote signature is a CIP-0206 FN-DSA-512 signature object over the announcing RB
 * hash's raw 32 bytes ({@link PqLeiosVotes#verifyVote}), carried in the same {@link
 * DemoLeiosNotify.Vote} wire shape whose signature field the context-free decoder already
 * accepts as either 48-byte BLS or a PQ object.
 *
 * <p>Per-pool vote keys are registered at boot by the producer wiring (pool id hex → key);
 * {@link #castFor(byte[], byte[])} refuses pools with no registered PQ vote key rather than
 * silently falling back to a BLS vote peers on a PQ network would reject as legacy.
 */
public final class PqLeiosVoteCaster {

  private static final ConcurrentHashMap<String, PqWalletKeys.SigSkey> VOTE_KEYS =
      new ConcurrentHashMap<>();

  private final PqWalletKeys.SigSkey voteKey;
  private final int voterId;

  public PqLeiosVoteCaster(PqWalletKeys.SigSkey voteKey, int voterId) {
    if (voteKey.alg() != PqAlgId.FN_DSA_512) {
      throw new IllegalArgumentException(
          "Leios vote keys are FN-DSA-512, not " + voteKey.alg().displayName());
    }
    this.voteKey = voteKey;
    this.voterId = voterId;
  }

  /** Register a pool's FN-DSA-512 vote key by pool id (producer wiring, at PQ key load). */
  public static void register(byte[] poolId, PqWalletKeys.SigSkey voteKey) {
    if (voteKey != null) {
      VOTE_KEYS.put(HexFormat.of().formatHex(poolId), voteKey);
    }
  }

  /** The registered vote key for {@code poolId}, if any. */
  public static Optional<PqWalletKeys.SigSkey> registeredKey(byte[] poolId) {
    return Optional.ofNullable(VOTE_KEYS.get(HexFormat.of().formatHex(poolId)));
  }

  /** Drop every registration (tests, key rotation). */
  public static void clearRegistrations() {
    VOTE_KEYS.clear();
  }

  /**
   * Cast this seat's vote for the announcing RB {@code rbHash}: an FN-DSA-512 signature object
   * over the raw hash. Empty when PQ votes are not enabled on this network — the caller keeps
   * the classical BLS path then.
   */
  public Optional<DemoLeiosNotify.Vote> castFor(byte[] rbHash) {
    if (!PqNodeGate.pqLeiosVotesEnabled()) {
      return Optional.empty();
    }
    byte[] signature = voteKey.signObject(rbHash.clone());
    return Optional.of(new DemoLeiosNotify.Vote(rbHash.clone(), voterId, signature));
  }

  /**
   * Cast {@code poolId}'s vote under its registered key and {@code voterId}; empty when PQ
   * votes are disabled or the pool has no registered PQ vote key.
   */
  public static Optional<DemoLeiosNotify.Vote> castFor(byte[] poolId, int voterId, byte[] rbHash) {
    if (!PqNodeGate.pqLeiosVotesEnabled()) {
      return Optional.empty();
    }
    return registeredKey(poolId)
        .map(k -> new PqLeiosVoteCaster(k, voterId))
        .flatMap(c -> c.castFor(rbHash));
  }

  /** Verify an incoming FN-DSA-512 vote under the gate (see {@link PqLeiosVotes#verifyVote}). */
  public static boolean verifyVote(byte[] voterPkObj, byte[] rbHash, byte[] sigObj) {
    return PqLeiosVotes.verifyVote(voterPkObj, rbHash, sigObj, PqNodeGate.config());
  }

  /** This seat's FN-DSA-512 verification key object. */
  public byte[] publicKeyObject() {
    return voteKey.verificationKeyObject();
  }

  /** The committee {@code voter_id} this caster votes under. */
  public int voterId() {
    return voterId;
  }

  /** The vote signing key (seed held by {@link PqWalletKeys.SigSkey}). */
  public PqWalletKeys.SigSkey voteKey() {
    return voteKey;
  }
}
