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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * CON-23: {@code resolveSignerSeat} carried dead drift-tolerance machinery — an unread {@code
 * claimedStake}/{@code signerStake} pair and an unreferenced {@code withinDriftTolerance} helper (+
 * its ppm constant) — next to a hard-coded {@code RESOLVE_UNRECOVERABLE}. The dead code is removed;
 * the fail-closed contract it obscured is pinned here: a vote that verifies only under ANOTHER seat
 * is dropped whether the two seats' stakes are far apart or within the old 1% tolerance band
 * (L-VOTEID: the voter_id is not signed, so there is no tolerance to apply).
 */
final class Regression_con23_no_drift_tolerance_applied {

  private static byte[] pid(int n) {
    byte[] b = new byte[28];
    b[0] = (byte) (n >>> 8);
    b[1] = (byte) n;
    b[27] = 0x17;
    return b;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 13 + i);
    }
    return b;
  }

  private static List<byte[]> keys(LeiosCommittee c) {
    List<byte[]> keys = new ArrayList<>();
    for (LeiosCommittee.Member m : c.members()) {
      keys.add(BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(m.poolId())));
    }
    return keys;
  }

  private static byte[] sign(LeiosCommittee c, int seat, byte[] rbHash) {
    BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(c.member(seat).orElseThrow().poolId());
    return BlsVote.signDemoVote(sk, LeiosVoteTally.preimage(rbHash));
  }

  @Test
  @DisplayName("CON-23: a within-tolerance cross-seat vote still fails closed")
  void nearWeightCrossSeatVoteIsUnrecoverable() {
    System.setProperty("cardano.bean.leios.recovery.log", "false");
    // Adjacent seats differ by 1 in ~1M: far inside the removed 1% tolerance band.
    List<PoolStake> dist = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      dist.add(new PoolStake(pid(i), 1_000_000L + i));
    }
    LeiosCommittee c = LeiosCommittee.select(dist, 1, 1);
    byte[] rbHash = rb(11);
    LeiosVoteTally tally = new LeiosVoteTally(c, keys(c), rbHash, 3, 4);

    // Seat 1 signed, claimed as seat 0: near-equal weights, but the claim is unauthenticated.
    assertFalse(tally.offer(new CastVote(rbHash, 0, sign(c, 1, rbHash))));
    assertEquals(1, tally.unrecoverableCount(), "cross-seat verification is dropped, not placed");
    assertEquals(0, tally.invalidCount());
    assertEquals(0, tally.collectedCount(), "nothing is counted from another seat's signature");
  }

  @Test
  @DisplayName("CON-23: a far-weight cross-seat vote still fails closed")
  void farWeightCrossSeatVoteIsUnrecoverable() {
    System.setProperty("cardano.bean.leios.recovery.log", "false");
    List<PoolStake> dist = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      dist.add(new PoolStake(pid(i), 1_000_000L * (i + 1))); // far apart: no tolerance question
    }
    LeiosCommittee c = LeiosCommittee.select(dist, 1, 1);
    byte[] rbHash = rb(12);
    LeiosVoteTally tally = new LeiosVoteTally(c, keys(c), rbHash, 3, 4);

    assertFalse(tally.offer(new CastVote(rbHash, 0, sign(c, 7, rbHash))));
    assertEquals(1, tally.unrecoverableCount());
    assertEquals(0, tally.invalidCount());
    assertEquals(0, tally.collectedCount());
  }
}
