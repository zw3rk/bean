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
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Casts this node's <b>Leios committee votes</b> (CIP-0164 §5; participation Level 2) — the
 * SPO-side vote-casting + diffusion policy on top of the pure {@link BlsVote} signing step. On each
 * <em>validated</em> Endorser Block it BLS-signs under the real Leios scheme ({@link
 * BlsVote#signLeios}, DST {@code "Leios"}) with the demo wire's {@code slot} as the signing
 * augmentation, and emits a wire {@link DemoLeiosNotify.Vote} (slot, eb_hash, voter_id, 48-byte G1
 * signature) — the demo-wire shape the prototype relays — for diffusion over {@code LeiosNotify}
 * (inject into a {@code LeiosRelayStore}). (The CIP-faithful eid-keyed {@code LeiosVote} is the
 * non-demo path; the demo wire is throwaway and the prototype is trust-no-verify.)
 *
 * <p><b>At most one vote per EB.</b> A committee member equivocates if it signs two different votes
 * for the same EB; this caster votes once per {@code eb_hash} (a concurrent dedup set) so the
 * higher loop cannot accidentally double-cast on a re-offer or reconnect.
 *
 * <p><b>What is bean code vs gated.</b> The cryptography + diffusion here are pure bean code and
 * fully testable: a cast vote verifies under this node's public key ({@link BlsVote#verify}) and is
 * a valid prime-order G1 point — exactly the structural check the live relay applies. What is
 * <em>external</em>: (1) real committee membership + the {@code voter_id} derive from the magic-164
 * Fait-Accompli stake distribution, which bean does not track (so {@code voterId} is supplied
 * explicitly here); (2) the live node only <em>accepts</em> a vote once the BLS key is registered
 * on-chain and the ciphersuite/preimage are frozen.
 *
 * <p><b>PIN-AT-BUILD (pre-freeze, following upstream).</b> The exact signing-message preimage, the
 * BLS ciphersuite/DST ({@link BlsVote}), and whether the vote's {@code slot} is the EB's slot or
 * the announcing RB's slot are not frozen in CIP-0164, and the prototype relay does not expose the
 * committee key registry to reverse them from a live vote. bean follows its working convention
 * (8-byte big-endian slot ‖ 32-byte hash); re-pin against the prototype source (ouroboros-consensus
 * PR&nbsp;#2074 {@code LeiosDemoTypes}) + {@code crypto-benchmarks.rs} at the freeze. See {@code
 * lode/research/leios/testnet-wire.md} and {@code lode/plan/leios-participation.md}.
 */
public final class LeiosVoteCaster {

  /** The live wire encodes {@code voter_id} as a CBOR word16 — keep it in range. */
  private static final int MAX_VOTER_ID = 0xFFFF;

  private final BigInteger secretKey;
  private final int voterId;

  /** Endorser-block hashes (hex) this caster has already voted for — at most one vote per EB. */
  private final Set<String> voted = ConcurrentHashMap.newKeySet();

  /**
   * @param secretKey this node's registered BLS voting secret key (e.g. {@code
   *     LeiosVotingKey.loadFrom(dir).secretKey()})
   * @param voterId this node's index in the epoch's Fait-Accompli committee (word16). Supplied
   *     explicitly because deriving it needs the magic-164 stake distribution bean does not track.
   */
  public LeiosVoteCaster(BigInteger secretKey, int voterId) {
    if (voterId < 0 || voterId > MAX_VOTER_ID) {
      throw new IllegalArgumentException("voter_id must be a word16 (0.." + MAX_VOTER_ID + ")");
    }
    this.secretKey = secretKey;
    this.voterId = voterId;
  }

  /**
   * Cast a committee vote for the Endorser Block {@code ebHash} (at {@code slot}), at most once per
   * EB. Returns empty when this caster has already voted for that {@code ebHash} (no equivocation).
   * The returned vote's signature verifies under {@link #publicKey()} via {@link
   * BlsVote#verifyLeios}{@code (pk, slotAug(slot), ebHash, sig)}.
   */
  public Optional<DemoLeiosNotify.Vote> castFor(long slot, byte[] ebHash) {
    if (!voted.add(HexFormat.of().formatHex(ebHash))) {
      return Optional.empty(); // already voted for this EB — do not equivocate
    }
    byte[] signature = BlsVote.signLeios(secretKey, slotAug(slot), ebHash);
    return Optional.of(new DemoLeiosNotify.Vote(slot, ebHash, voterId, signature));
  }

  /** The demo wire's signing augmentation: the slot as 8 big-endian bytes (stands in for eid). */
  public static byte[] slotAug(long slot) {
    byte[] a = new byte[8];
    for (int i = 0; i < 8; i++) {
      a[i] = (byte) (slot >>> (56 - 8 * i));
    }
    return a;
  }

  /** This node's BLS voting public key (96-byte compressed G2) — what gets registered on-chain. */
  public byte[] publicKey() {
    return BlsVote.publicKey(secretKey);
  }

  /** This node's committee {@code voter_id}. */
  public int voterId() {
    return voterId;
  }
}
