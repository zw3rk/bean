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

import com.zw3rk.bean.crypto.BlsVote;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Verifies <b>live committee votes</b> on the magic-164 prototype against candidate pools, to
 * confirm bean's vote scheme is byte-exact with the network <em>before</em> casting anything (and
 * to learn the {@code voter_id} ↔ pool mapping). For each candidate pool id it derives that pool's
 * BLS voting key exactly as the prototype does ({@link BlsVote#demoVoteSecretKeyFromPoolId} →
 * {@link BlsVote#publicKey}), then checks an observed vote with {@link BlsVote#verifyDemoVote} over
 * the prototype's signable message ({@link LeiosVoteCaster#signableMessage}).
 *
 * <p>If any live vote verifies under a candidate's derived key, the <b>whole</b> scheme is
 * confirmed against the live wire (key derivation + IETF-POP DST + the CBOR slot-width) with no
 * registration — the cold key really is the vote key. Pure + immutable; safe to share across
 * virtual threads.
 */
public final class LeiosVoteVerifier {

  /** A candidate committee pool: its 28-byte id (cold-key hash) and its derived BLS voting key. */
  public record Candidate(byte[] poolId, byte[] votingKey) {}

  private final List<Candidate> candidates;

  private LeiosVoteVerifier(List<Candidate> candidates) {
    this.candidates = candidates;
  }

  /**
   * Build a verifier for the given candidate pool ids (cold-key hashes), deriving each pool's
   * voting key. An empty list yields a verifier that matches nothing (a no-op). Non-empty candidate
   * derivation is refused when the Leios/Dijkstra prototype is disabled ({@code
   * !LeiosPrototype.active().atLeast(W42)}).
   */
  public static LeiosVoteVerifier of(List<byte[]> poolIds) {
    Objects.requireNonNull(poolIds, "poolIds must not be null");
    if (poolIds.isEmpty()) {
      return new LeiosVoteVerifier(List.of());
    }
    if (!com.zw3rk.bean.ledger.conway.LeiosPrototype.active()
            .atLeast(com.zw3rk.bean.ledger.conway.LeiosPrototype.W42)) {
      throw new IllegalStateException(
          "demo vote-key derivation from poolId is refused when no Leios generation is"
              + " armed (start with --leios)");
    }
    List<Candidate> cs = new ArrayList<>(poolIds.size());
    for (byte[] poolId : poolIds) {
      byte[] vk = BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(poolId));
      cs.add(new Candidate(poolId.clone(), vk));
    }
    return new LeiosVoteVerifier(List.copyOf(cs));
  }

  /**
   * Build a verifier for {@code poolIds} on {@code networkMagic}, refusing public network magics
   * (mainnet {@code 764824073}, preprod {@code 1}, preview {@code 2}).
   */
  public static LeiosVoteVerifier of(List<byte[]> poolIds, long networkMagic) {
    Objects.requireNonNull(poolIds, "poolIds must not be null");
    if (LeiosVoteCaster.isPublicNetworkMagic(networkMagic)) {
      throw new IllegalArgumentException(
          "demo vote-key derivation from poolId is refused on public network magic "
              + networkMagic);
    }
    return of(poolIds);
  }

  /** Whether any candidate pools are configured. */
  public boolean isEmpty() {
    return candidates.isEmpty();
  }

  public int candidateCount() {
    return candidates.size();
  }

  /**
   * The candidate pool id whose derived voting key verifies this vote — over the respin 34-byte
   * preimage {@code 0x58 0x20 ‖ rbHash} ({@link LeiosVoteCaster#signableMessage}) — or empty if
   * none does. A match confirms the demo-wire vote scheme against the live network.
   */
  public Optional<byte[]> whichPool(byte[] rbHash, byte[] signature) {
    byte[] message = LeiosVoteCaster.signableMessage(rbHash);
    for (Candidate c : candidates) {
      if (BlsVote.verifyDemoVote(c.votingKey(), message, signature)) {
        return Optional.of(c.poolId().clone());
      }
    }
    return Optional.empty();
  }
}
