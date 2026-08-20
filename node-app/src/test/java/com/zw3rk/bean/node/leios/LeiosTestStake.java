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

import com.zw3rk.bean.consensus.leios.LeiosBlsStake;
import com.zw3rk.bean.consensus.leios.LeiosSeatCommittee;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Test fixtures for the w32 committee: turn a plain {@link PoolStake} distribution into one whose
 * pools carry a registered, PoP-verifying {@code leios_key}, plus the matching operator secrets.
 *
 * <p>Under w32 a seat is only votable when the pool's key is <em>on chain</em>, so a fixture built
 * from bare {@code PoolStake} yields an unkeyed seat, {@code build} correctly declines, and the
 * test's {@code orElseThrow} throws {@code NoSuchElementException}. That is the committee doing its
 * job — the fixtures simply predate it. These helpers supply the missing registration.
 *
 * <p>The secret is derived deterministically from the pool id purely so a test can hold both sides
 * of the same key without threading a keypair through every harness. That is a <b>test</b>
 * convenience and deliberately <em>not</em> the retired pre-w32 rule that derived a pool's voting
 * key from its id: here the key still has to be registered in the distribution to be usable, which
 * is exactly the property under test. Nothing outside test sources may derive a key this way.
 */
final class LeiosTestStake {

  private LeiosTestStake() {}

  private static final HexFormat HEX = HexFormat.of();

  /**
   * A deterministic BLS scalar for a pool id. IETF KeyGen already hashes and reduces its IKM, so
   * copying the 28-byte pool id into a 32-byte buffer is a sufficient (and stable) seed.
   */
  static BigInteger secretFor(byte[] poolId) {
    byte[] ikm = new byte[32];
    System.arraycopy(poolId, 0, ikm, 0, Math.min(poolId.length, ikm.length));
    return BlsVote.secretKeyFromIetfKeygen(ikm);
  }

  /**
   * The w32 distribution for {@code dist}: same pools, each key registered, and σ <b>renormalised
   * against the distribution total</b>.
   *
   * <p>The renormalisation is load-bearing, not tidying. Most fixtures use the two-argument {@link
   * PoolStake#PoolStake(byte[], long)}, which documents σ as {@code stake/1} because it only ever
   * needed to <em>order</em> pools. Carried into w32 unchanged, {@code new PoolStake(p, 100)} means
   * σ = 100 — and {@link LeiosSeatCommittee#select} truncates at σ_c = 99/100, so the first pool
   * alone would fill the committee and every migrated fixture would silently collapse to one seat
   * while still passing. Dividing by Σstake restores the ledger's real σ (a fraction summing to 1)
   * and preserves the committee shape each fixture was written for.
   */
  static List<LeiosBlsStake> keyed(List<PoolStake> dist) {
    long total = totalStake(dist);
    return dist.stream().map(p -> keyed(p, total)).toList();
  }

  /** One pool's w32 entry, carrying the public key and possession proof for {@link #secretFor}. */
  static LeiosBlsStake keyed(PoolStake p, long totalStake) {
    BigInteger s = secretFor(p.poolId());
    return new LeiosBlsStake(
        p.poolId(), p.stake(), totalStake, BlsVote.publicKey(s), BlsVote.possessionProof(s));
  }

  /** A pool that registered no {@code leios_key} — present in the distribution, but unvotable. */
  static LeiosBlsStake keyless(PoolStake p, long totalStake) {
    return LeiosBlsStake.keyless(p.poolId(), p.stake(), totalStake);
  }

  /** Σstake over the distribution — the σ denominator. Never zero, so σ stays well-formed. */
  static long totalStake(List<PoolStake> dist) {
    long total = 0;
    for (PoolStake p : dist) {
      total = Math.addExact(total, p.stake());
    }
    return total == 0 ? 1L : total;
  }

  /** The operator secrets for the pools this bean runs, keyed by pool-id hex as {@code build} wants. */
  static Map<String, BigInteger> operators(List<byte[]> localPoolIds) {
    Map<String, BigInteger> out = new LinkedHashMap<>();
    for (byte[] id : localPoolIds) {
      out.put(HEX.formatHex(id), secretFor(id));
    }
    return Map.copyOf(out);
  }
}
