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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * L-VFLOOD (2026-09-21 review): a vote whose claimed seat's key does not verify it fell into the
 * WP16 recovery scan, which ran one full BLS verification per committee seat — O(committee)
 * pairings per junk vote, on the drain thread under the RB monitor, 65 536 votes per message. The
 * scan now goes through a per-tally keyring: one pairing per scanned signature plus one per seat
 * per TALLY. The acceptance rule is untouched (L-VOTEID is owner-blocked): the same seats are tried
 * in the same order under an equivalent predicate.
 *
 * <p>The cost is asserted on {@link LeiosVoteTally#signatureCheckCount()}, a machine-independent
 * pairing count, driven far past the bound (many junk votes against a sizeable committee) so the
 * pre-fix O(N)-per-vote scan cannot pass.
 */
final class Regression_LVFLOOD_recovery_cost_bounded {

  private static final int N = 40;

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

  /** N pools in the dense ~1M cluster: every adjacent pair is within the 1% drift tolerance. */
  private static LeiosCommittee committee() {
    List<PoolStake> dist = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      dist.add(new PoolStake(pid(i), 1_000_000L + i));
    }
    return LeiosCommittee.select(dist, 1, 1);
  }

  private static List<byte[]> keys(LeiosCommittee c) {
    List<byte[]> keys = new ArrayList<>();
    for (LeiosCommittee.Member m : c.members()) {
      keys.add(BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(m.poolId())));
    }
    return keys;
  }

  private static byte[] sign(LeiosCommittee c, int seat, byte[] rb) {
    BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(c.member(seat).orElseThrow().poolId());
    return BlsVote.signDemoVote(sk, LeiosVoteTally.preimage(rb));
  }

  @Test
  @DisplayName("(-) junk votes with a valid signature point cost O(1) pairings each, not O(N)")
  void junkVoteCostIsIndependentOfCommitteeSize() {
    System.setProperty("cardano.bean.leios.recovery.log", "false");
    LeiosCommittee c = committee();
    byte[] rb = rb(1);
    LeiosVoteTally tally = new LeiosVoteTally(c, keys(c), rb, 3, 4);
    // A real committee signature over ANOTHER RB: a valid G1 point that no key verifies here —
    // the attacker's cheapest worst case (it defeats any "is this a curve point" pre-check).
    byte[] foreign = sign(c, 0, rb(2));
    int junk = 100;
    for (int i = 0; i < junk; i++) {
      assertFalse(tally.offer(new CastVote(rb, i % N, foreign)));
    }
    assertEquals(junk, tally.invalidCount(), "every junk vote reached resolution and was dropped");
    // Per vote: the fast-path check and e(sig, g2); per tally: each seat's e(H(m), pk) once.
    long bound = 2L * junk + N;
    assertTrue(
        tally.signatureCheckCount() <= bound,
        "pairings " + tally.signatureCheckCount() + " > " + bound + " (pre-fix: " + junk * N + ")");
  }

  @Test
  @DisplayName(
      "(+) a full committee counts on the fast path; drift-permuted votes fail closed (L-VOTEID)")
  void legitimateFullCommitteeStillCounts() {
    System.setProperty("cardano.bean.leios.recovery.log", "false");
    LeiosCommittee c = committee();
    byte[] rb = rb(3);
    LeiosVoteTally tally = new LeiosVoteTally(c, keys(c), rb, 3, 4);
    // Seats 0..9 are σ-drift permuted in adjacent pairs (the network seats the pool bean holds at
    // s^1 at s); seats 10..39 agree. Every vote is genuine.
    int permuted = 10;
    for (int s = 0; s < N; s++) {
      int signer = s < permuted ? s ^ 1 : s;
      assertEquals(
          s >= permuted,
          tally.offer(new CastVote(rb, s, sign(c, signer, rb))),
          "seat " + s + (s < permuted ? " is permuted: dropped" : " counts"));
    }
    assertEquals(N - permuted, tally.collectedCount(), "the fast-path votes were counted");
    assertEquals(0, tally.recoveredCount(), "identity recovery no longer exists");
    assertEquals(0, tally.invalidCount());
    assertEquals(permuted, tally.unrecoverableCount(), "each permuted vote verified elsewhere");
    assertTrue(tally.hasQuorum(), "30 of 40 near-equal seats still clear τ");
  }

  @Test
  @DisplayName("(+) a weight-distant signer is still UNRECOVERABLE, not silently INVALID")
  void distantSignerClassificationIsUnchanged() {
    System.setProperty("cardano.bean.leios.recovery.log", "false");
    List<PoolStake> dist = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      dist.add(new PoolStake(pid(i), 1_000_000L * (i + 1))); // far apart: no drift tolerance
    }
    LeiosCommittee c = LeiosCommittee.select(dist, 1, 1);
    byte[] rb = rb(4);
    LeiosVoteTally tally = new LeiosVoteTally(c, keys(c), rb, 3, 4);
    assertFalse(tally.offer(new CastVote(rb, 0, sign(c, N - 1, rb))));
    assertEquals(1, tally.unrecoverableCount());
    assertEquals(0, tally.invalidCount());
  }
}
