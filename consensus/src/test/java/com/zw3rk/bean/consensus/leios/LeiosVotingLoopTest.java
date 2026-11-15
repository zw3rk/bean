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
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import java.math.BigInteger;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * T2.4 — {@link LeiosVotingLoop}: the policy gate around {@link LeiosVoter}. A committee member casts
 * a verifiable vote for an announced EB only after the {@code 3·L_hdr} equivocation window opens, and
 * at most once per EB (no equivocation). A non-member, or a vote attempted before the window, yields
 * nothing.
 */
final class LeiosVotingLoopTest {

  private static byte[] pid(int n) {
    return new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n};
  }

  private static LeiosCommittee committee() {
    return LeiosCommittee.select(
        List.of(new PoolStake(pid(1), 100), new PoolStake(pid(2), 80), new PoolStake(pid(3), 60)),
        1,
        1);
  }

  /** L_hdr=2 ⇒ equivocation window = 6 slots. */
  private static LeiosParams params() {
    return new LeiosParams(2, 4, 4, 90_000, 65_536, 10_000_000, 99, 100, 3, 4);
  }

  @Test
  void memberVotesOnceAfterTheEquivocationWindowOpens() {
    LeiosVotingLoop loop = new LeiosVotingLoop(committee(), params());
    byte[] poolId = pid(2);
    BigInteger sk = BlsVote.secretKeyFromSeed(poolId);
    byte[] eb = new byte[32];
    byte[] eid = new byte[8];
    long announceSlot = 100;

    // Before the window (now < announce + 3*L_hdr = 106): no vote.
    assertTrue(loop.maybeVote(poolId, sk, eid, eb, announceSlot, 105).isEmpty(), "window not open");

    // At/after the window: a verifiable persistent vote.
    Optional<LeiosVote> v = loop.maybeVote(poolId, sk, eid, eb, announceSlot, 106);
    assertTrue(v.isPresent(), "window open ⇒ member votes");
    LeiosVote.Persistent p = (LeiosVote.Persistent) v.get();
    assertTrue(BlsVote.verifyPersistentVote(BlsVote.publicKey(sk), eid, eb, p.voteSignature()));

    // At most one vote per EB — a second call for the same EB, still in the window, yields
    // nothing. (Slot 200, as before HC63, is past the deadline and would be empty for that alone.)
    assertTrue(loop.maybeVote(poolId, sk, eid, eb, announceSlot, 107).isEmpty(), "no equivocation");
  }

  @Test
  void hc63ALateCastIsRefusedAtTheDeadline() {
    // HC63: L_hdr 2 s, L_vote 4 s, 1 s slots — the window is [announce + 6, announce + 10].
    // Upstream
    // refuses a cast past the deadline (TooLate); maybeVote checked only the opening.
    LeiosVotingLoop loop = new LeiosVotingLoop(committee(), params());
    byte[] poolId = pid(2);
    BigInteger sk = BlsVote.secretKeyFromSeed(poolId);
    assertTrue(
        loop.maybeVote(poolId, sk, new byte[8], new byte[32], 100, 111).isEmpty(), "too late");
    assertEquals(0, loop.votedCount(), "a refused late cast takes no dedup mark");
    assertTrue(
        loop.maybeVote(poolId, sk, new byte[8], new byte[32], 100, 110).isPresent(),
        "the deadline slot itself is still in time");
  }

  @Test
  void nonMemberNeverVotes() {
    LeiosVotingLoop loop = new LeiosVotingLoop(committee(), params());
    byte[] outsider = pid(99);
    assertTrue(
        loop.maybeVote(
                outsider, BlsVote.secretKeyFromSeed(outsider), new byte[8], new byte[32], 10, 1000)
            .isEmpty(),
        "non-member does not vote even with the window open");
  }

  @Test
  void distinctEbsEachGetAVote() {
    LeiosVotingLoop loop = new LeiosVotingLoop(committee(), params());
    byte[] poolId = pid(1);
    BigInteger sk = BlsVote.secretKeyFromSeed(poolId);
    byte[] eb1 = new byte[32];
    byte[] eb2 = new byte[32];
    eb2[0] = 1;
    // Inside the vote window [6, 10] of an EB announced at 0 (HC63: slot 100 is past it).
    assertTrue(loop.maybeVote(poolId, sk, new byte[8], eb1, 0, 8).isPresent());
    assertTrue(loop.maybeVote(poolId, sk, new byte[8], eb2, 0, 8).isPresent());
    assertEquals(2, loop.votedCount());
  }

  /**
   * A-LOW (2026-08-17 review) — the at-most-one-vote dedup keys on {@code (electionId, ebHash)}, not
   * on {@code ebHash} alone.
   *
   * <p>(−) Keying on the EB hash alone silently refused a vote for the same EB legitimately
   * re-elected in a later round. (+) Within one election a repeat is still refused — the signature
   * binds both values ({@code LeiosVoter.vote} signs over {@code (electionId, ebHash)}), so two votes
   * across two elections are two distinct statements and cannot be replayed against each other.
   */
  @Test
  void theSameEbReElectedInALaterRoundGetsAVoteButARepeatInOneRoundDoesNot() {
    LeiosVotingLoop loop = new LeiosVotingLoop(committee(), params());
    byte[] poolId = pid(2);
    BigInteger sk = BlsVote.secretKeyFromSeed(poolId);
    byte[] eb = new byte[32];
    byte[] round1 = new byte[8];
    byte[] round2 = new byte[8];
    round2[7] = 1;

    // Inside the vote window [6, 10] of an EB announced at 0 (HC63: slot 100 is past it).
    assertTrue(loop.maybeVote(poolId, sk, round1, eb, 0, 8).isPresent(), "round 1 votes");
    assertTrue(
        loop.maybeVote(poolId, sk, round1, eb, 0, 8).isEmpty(),
        "a repeat inside round 1 is still refused — that is the equivocation rule");
    Optional<LeiosVote> reElected = loop.maybeVote(poolId, sk, round2, eb, 0, 8);
    assertTrue(reElected.isPresent(), "the same EB re-elected in round 2 may be voted for");
    LeiosVote.Persistent p = (LeiosVote.Persistent) reElected.get();
    assertTrue(
        BlsVote.verifyPersistentVote(BlsVote.publicKey(sk), round2, eb, p.voteSignature()),
        "and that vote is bound to round 2, so it is not a replay of round 1");
    assertFalse(
        BlsVote.verifyPersistentVote(BlsVote.publicKey(sk), round1, eb, p.voteSignature()),
        "the round-2 signature does not verify as a round-1 vote");
    assertEquals(2, loop.votedCount());
  }

  @Test
  void onCommitteeReflectsMembership() {
    LeiosVotingLoop loop = new LeiosVotingLoop(committee(), params());
    assertTrue(loop.onCommittee(pid(1)));
    assertFalse(loop.onCommittee(pid(99)));
  }
}
