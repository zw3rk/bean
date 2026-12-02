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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosBlsStake;
import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * A pool whose Leios key was ROTATED keeps voting, provided the node holds the rotation pair —
 * {@code prototype-2026w38}, "a producer can vote with more than one BLS key at once".
 *
 * <p><b>The bug.</b> A committee seat is keyed by the verification key the pool has registered
 * on-chain <em>now</em>. {@code buildW32CommitteeState} compares the seat's registered key against
 * the node's loaded signing key and drops the pool when they differ — which is right, because
 * signing under a stale key emits votes no peer can verify. With exactly one key per pool that made
 * a rotation a guaranteed blackout: from the moment the new key is registered until the node is
 * restarted with the new file, the pool holds its seat and cannot vote. Since {@code
 * prototype-2026w36} keys EXPIRE and must be rotated, so this is a scheduled outage, not a rare
 * one, and a lapsed key does not free the seat — the committee weight is simply dead.
 *
 * <p>The fix carries every loaded key for a pool and votes with whichever one the seat names.
 */
final class Regression_w38_rotation_pair_keeps_a_pool_voting {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] poolId(int n) {
    byte[] id = new byte[28];
    id[26] = (byte) (n >> 8);
    id[27] = (byte) n;
    return id;
  }

  private static BigInteger sk(int seed) {
    byte[] ikm = new byte[32];
    ikm[31] = (byte) seed;
    ikm[0] = (byte) (seed * 13 + 7);
    return BlsVote.secretKeyFromIetfKeygen(ikm);
  }

  /** A w32 distribution entry whose on-chain {@code leios_key} is {@code registered}. */
  private static LeiosBlsStake registeredWith(
      int n, BigInteger registered, long stake, long total) {
    return new LeiosBlsStake(
        poolId(n),
        stake,
        stake,
        total,
        BlsVote.publicKey(registered),
        BlsVote.possessionProof(registered, BlsVote.PopDst.SIGNING_SUITE));
  }

  private static Optional<LeiosProducerService.CommitteeState> state(
      List<LeiosBlsStake> dist, Map<String, List<BigInteger>> operators, List<byte[]> locals) {
    return LeiosProducerService.buildCommitteeState(
        0, LeiosTestStake.distribution(dist), operators, locals);
  }

  /** The rotation: the pool used to sign with OLD and has just registered NEW on-chain. */
  private static final BigInteger OLD = sk(41);

  private static final BigInteger NEW = sk(42);

  /**
   * (−) The pre-w38 shape: the node holds ONLY the superseded key. The seat names the new key, so
   * the pool must NOT be seated as a local voter — signing with OLD would be unverifiable. This arm
   * pins the behaviour that is correct and must not change.
   */
  @Test
  void theSupersededKeyAloneStillCannotVote() {
    LeiosProducerService.CommitteeState s =
        state(
                List.of(registeredWith(1, NEW, 100, 100)),
                Map.of(HEX.formatHex(poolId(1)), List.of(OLD)),
                List.of(poolId(1)))
            .orElseThrow();

    assertTrue(
        s.localPools().isEmpty(),
        "a pool holding only the superseded key must stay mute, not sign unverifiably");
  }

  /**
   * (+) With the rotation PAIR loaded, the pool votes — and votes with the key the seat actually
   * names, not merely the first one on disk.
   */
  @Test
  void theRotationPairVotesWithTheRegisteredKey() {
    LeiosProducerService.CommitteeState s =
        state(
                List.of(registeredWith(1, NEW, 100, 100)),
                Map.of(HEX.formatHex(poolId(1)), List.of(OLD, NEW)),
                List.of(poolId(1)))
            .orElseThrow();

    assertEquals(1, s.localPools().size(), "the rotation pair must keep the pool voting");
    assertEquals(
        NEW,
        s.localPools().get(0).votingSecretKey(),
        "must sign with the key the seat names, not the first key on disk");
  }

  /** Order must not matter: the registered key is selected whichever side of the pair it is. */
  @Test
  void theRegisteredKeyIsSelectedRegardlessOfFileOrder() {
    LeiosProducerService.CommitteeState s =
        state(
                List.of(registeredWith(1, OLD, 100, 100)),
                Map.of(HEX.formatHex(poolId(1)), List.of(OLD, NEW)),
                List.of(poolId(1)))
            .orElseThrow();

    assertEquals(1, s.localPools().size());
    assertEquals(OLD, s.localPools().get(0).votingSecretKey());
  }

  /** A pool that registered a key matching NEITHER half stays mute. */
  @Test
  void aPairThatMatchesNothingStaysMute() {
    LeiosProducerService.CommitteeState s =
        state(
                List.of(registeredWith(1, sk(43), 100, 100)),
                Map.of(HEX.formatHex(poolId(1)), List.of(OLD, NEW)),
                List.of(poolId(1)))
            .orElseThrow();

    assertTrue(s.localPools().isEmpty());
  }
}
