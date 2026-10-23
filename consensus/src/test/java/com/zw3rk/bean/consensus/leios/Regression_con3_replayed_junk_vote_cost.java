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
 * CON-3: a junk vote used to pay full BLS signer resolution on EVERY offer — a replayed forged vote
 * re-ran the fast-path verification plus the recovery scan each time, with no negative cache.
 * Rejected signatures are now remembered per tally (bounded), so a replay is dropped on lookup
 * without spending a pairing, while the accept/reject verdicts are unchanged.
 *
 * <p>The cost is asserted on {@link LeiosVoteTally#signatureCheckCount()}, the same
 * machine-independent pairing count the L-VFLOOD regression uses.
 */
final class Regression_con3_replayed_junk_vote_cost {

  private static final int N = 8;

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

  /** A real committee signature, but over ANOTHER RB — a valid G1 point no key verifies here. */
  private static byte[] foreignSig(LeiosCommittee c, int seed) {
    BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(c.member(0).orElseThrow().poolId());
    return BlsVote.signDemoVote(sk, LeiosVoteTally.preimage(rb(seed)));
  }

  private static byte[] genuineSig(LeiosCommittee c, int seat, byte[] rbHash) {
    BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(c.member(seat).orElseThrow().poolId());
    return BlsVote.signDemoVote(sk, LeiosVoteTally.preimage(rbHash));
  }

  @Test
  @DisplayName("CON-3: replaying a rejected signature spends no further pairings")
  void replayedJunkVoteCostsNothing() {
    System.setProperty("cardano.bean.leios.recovery.log", "false");
    LeiosCommittee c = committee();
    byte[] rbHash = rb(1);
    LeiosVoteTally tally = new LeiosVoteTally(c, keys(c), rbHash, 3, 4);

    byte[] junk = foreignSig(c, 2);
    assertFalse(tally.offer(new CastVote(rbHash, 0, junk)), "junk is rejected");
    long afterFirst = tally.signatureCheckCount();
    assertTrue(afterFirst > 0, "the first junk paid for its resolution");
    assertEquals(1, tally.invalidCount());
    assertEquals(1, tally.resolvedCount());

    // Same forged signature again, for another seat: still rejected, but the resolution is
    // served from the negative cache — no BLS work at all.
    assertFalse(tally.offer(new CastVote(rbHash, 1, junk)), "replayed junk is still rejected");
    assertEquals(
        afterFirst,
        tally.signatureCheckCount(),
        "a replayed rejection must not spend pairings (pre-fix: +"
            + (tally.signatureCheckCount() - afterFirst)
            + " checks)");
    assertEquals(2, tally.invalidCount(), "replays are still counted as invalid");
    assertEquals(2, tally.resolvedCount(), "replays still join the resolved denominator");
  }

  @Test
  @DisplayName("CON-3: the rejected-signature memory is bounded under distinct junk")
  void rejectedCacheIsBounded() {
    System.setProperty("cardano.bean.leios.recovery.log", "false");
    LeiosCommittee c = committee();
    // All-zero RB hash: outside the rb() image (whose bytes satisfy b[j] - b[0] == j), so none
    // of the foreign signatures below can accidentally be genuine for this tally.
    byte[] rbHash = new byte[32];
    LeiosVoteTally tally = new LeiosVoteTally(c, keys(c), rbHash, 3, 4);

    int distinct = LeiosVoteTally.REJECTED_CACHE_SIZE + 100;
    for (int i = 0; i < distinct; i++) {
      assertFalse(tally.offer(new CastVote(rbHash, i % N, foreignSig(c, 100 + i))));
    }
    assertEquals(distinct, tally.invalidCount(), "every distinct junk vote is still rejected");
    assertTrue(
        tally.rejectedCacheSize() <= LeiosVoteTally.REJECTED_CACHE_SIZE,
        "rejected memory stays bounded: "
            + tally.rejectedCacheSize()
            + " > "
            + LeiosVoteTally.REJECTED_CACHE_SIZE);
  }

  @Test
  @DisplayName("CON-3: a genuine vote is still accepted after junk from the same tally")
  void genuineVoteAcceptedAfterJunk() {
    System.setProperty("cardano.bean.leios.recovery.log", "false");
    LeiosCommittee c = committee();
    byte[] rbHash = rb(4);
    LeiosVoteTally tally = new LeiosVoteTally(c, keys(c), rbHash, 3, 4);

    assertFalse(tally.offer(new CastVote(rbHash, 0, foreignSig(c, 5))));
    assertTrue(
        tally.offer(new CastVote(rbHash, 3, genuineSig(c, 3, rbHash))),
        "the negative cache must never swallow a verifiable vote");
    assertEquals(1, tally.collectedCount());
    assertEquals(1, tally.invalidCount());
  }
}
