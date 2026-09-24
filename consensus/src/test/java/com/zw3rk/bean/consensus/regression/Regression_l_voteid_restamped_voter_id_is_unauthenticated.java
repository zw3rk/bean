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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.CastVote;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * L-VOTEID — the wire {@code voter_id} is <b>not authenticated</b>: the BLS preimage a committee
 * member signs is {@code 0x5820 ‖ rbHash} and nothing else, so the seat index a vote claims is
 * attacker-chosen plaintext that rides beside a genuine signature.
 *
 * <p>{@code LeiosVoteTally.resolveSignerSeat} answers "which committee key verifies this
 * signature", then accepts the CLAIMED seat anyway whenever the claimed seat's stake is within 1%
 * of the true signer's ({@code DRIFT_STAKE_TOLERANCE_PPM}). That tolerance exists for a real reason
 * — bean's own σ snapshot drifts from the network's and permutes near-equal-weight seats (WP16) —
 * but it cannot distinguish that case from a hostile re-stamp, because the two are byte-identical
 * locally.
 *
 * <p>Both attacks below cost one crafted packet per announcing RB and need no key material: the
 * attacker replays a signature it observed on the wire under a different {@code voter_id}.
 *
 * <ul>
 *   <li><b>In tolerance</b> — bit {@code j} is written with pool {@code p}'s signature and {@code
 *       p} is marked counted, so {@code p}'s genuine vote is then dropped as a duplicate signer.
 *       The aggregate holds {@code σ_p} while the bitfield names {@code j}, so the cert cannot
 *       verify under ANY committee. bean assembles it, embeds it, forges the CertRB, and every
 *       honest node rejects the block (the block-98458 class).
 *   <li><b>Out of tolerance</b> — the vote books {@code unrecoverableVotes}, which {@code
 *       certificate()} reads as proof that bean's seat ordering differs from the network's, so it
 *       drops bean's OWN bit and declines. One packet silently suppresses bean's certification.
 * </ul>
 *
 * <p>The fix this pins is to fail closed on the CLAIM rather than on bean's own bit: a vote whose
 * signature does not verify under the key at the seat it claims is dropped outright and leaves no
 * trace — no bitfield bit, no {@code countedSigners} entry blocking the genuine vote, and no
 * counter that an attacker can drive bean's certification decision with.
 *
 * <p><b>Cost.</b> Failing closed here retires WP16 signer-identity recovery, which is load-bearing
 * on the live magic-164 producer. See the report accompanying this branch.
 */
final class Regression_l_voteid_restamped_voter_id_is_unauthenticated {

  private static final byte[] RB_HASH = new byte[32];

  static {
    for (int i = 0; i < 32; i++) {
      RB_HASH[i] = (byte) (0xc0 + i);
    }
  }

  /** A distinct 28-byte pool id per seed. */
  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 11 + i);
    }
    return b;
  }

  /**
   * Seats run stake-ASCENDING, so: seat 0 = {@code pool(1)} at 1_000_000, seat 1 = {@code pool(2)}
   * at 1_000_005, seat 2 = {@code pool(3)} at 3_000_000, seat 3 = {@code pool(4)} at 5_000_000.
   *
   * <p>Seats 0 and 1 are the "dense cluster at exactly 1,000,000" the magic-164 runbook describes:
   * a gap of 5 against a tolerance bound of 10_000, so a signature from either is accepted under
   * the other's seat index. That pair is the attack surface.
   */
  private static final List<PoolStake> DIST =
      List.of(
          new PoolStake(pool(1), 1_000_000),
          new PoolStake(pool(2), 1_000_005),
          new PoolStake(pool(3), 3_000_000),
          new PoolStake(pool(4), 5_000_000));

  private static LeiosCommittee committee() {
    return LeiosCommittee.select(DIST, 1, 1);
  }

  private static List<byte[]> keys(LeiosCommittee c) {
    List<byte[]> keys = new ArrayList<>(c.size());
    for (LeiosCommittee.Member m : c.members()) {
      keys.add(BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(m.poolId())));
    }
    return keys;
  }

  /** A vote claiming {@code voterId}, carrying {@code signerPoolId}'s genuine signature. */
  private static CastVote voteBy(byte[] signerPoolId, int voterId) {
    BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(signerPoolId);
    return new CastVote(
        RB_HASH, voterId, BlsVote.signDemoVote(sk, LeiosVoteTally.preimage(RB_HASH)));
  }

  // -----------------------------------------------------------------------------------------
  // (−) the in-tolerance re-stamp — an invalid certificate, from one replayed packet
  // -----------------------------------------------------------------------------------------

  /**
   * (−) A vote carrying pool(2)'s signature but claiming seat 0 (pool(1)'s, 5 lovelace away) must
   * be DROPPED. It must not place bit 0, and — the half that makes the attack stick — it must not
   * mark pool(2) as counted, because that is what turns pool(2)'s own genuine vote into a
   * "duplicate signer" and leaves the forged bit in sole possession of the weight.
   */
  @Test
  @DisplayName("(−) a re-stamped vote is dropped and does not consume the genuine signer's slot")
  void aReStampedVoteIsDroppedAndLeavesNoTrace() {
    LeiosCommittee c = committee();
    LeiosVoteTally tally = new LeiosVoteTally(c, keys(c), RB_HASH, 3, 4);

    // The attacker observed pool(2)'s vote [rb, 1, σ] and re-emits it as [rb, 0, σ].
    assertFalse(
        tally.offer(voteBy(pool(2), 0)),
        "a signature that does not verify under the key at the seat it CLAIMS is unauthenticated"
            + " at that seat and must be dropped, not recovered onto the seat that does verify");
    assertEquals(0, tally.collectedCount(), "nothing is tallied from the forged packet");

    // The genuine vote must still get in: the forgery must not have consumed pool(2)'s slot.
    assertTrue(
        tally.offer(voteBy(pool(2), 1)),
        "pool(2)'s genuine vote at its own seat is still accepted — the re-stamp must not have"
            + " marked pool(2) counted");
    assertEquals(1, tally.collectedCount());

    // Carry the tally past τ honestly and check the forged bit never reached the bitfield.
    assertTrue(tally.offer(voteBy(pool(3), 2)));
    assertTrue(tally.offer(voteBy(pool(4), 3)));
    assertTrue(tally.hasQuorum(), "precondition: 9_000_005 of 10_000_005 clears τ=3/4");

    LeiosCert cert = tally.certificate().orElseThrow(() -> new AssertionError("a cert assembles"));
    List<Integer> bits = cert.voterIds(c.size());
    assertFalse(bits.contains(0), "the forged seat 0 must NOT own a bit — pool(1) never signed");
    assertEquals(List.of(1, 2, 3), bits, "only the three pools that actually signed are named");
    assertTrue(
        LeiosVoteTally.verify(c, keys(c), RB_HASH, cert, 3, 4),
        "and the certificate VERIFIES — the replayed packet cannot poison the aggregate");
  }

  // -----------------------------------------------------------------------------------------
  // (−) the out-of-tolerance re-stamp — a free suppression of bean's own certification
  // -----------------------------------------------------------------------------------------

  /**
   * (−) The cheaper variant: claim a seat OUTSIDE the 1% tolerance. The vote is already dropped
   * today, but it books {@code unrecoverableVotes}, and {@code certificate()} treats that counter
   * as evidence that bean's ordering differs from the network's — so it drops bean's own bit and,
   * when that bit is load-bearing, certifies nothing at all.
   *
   * <p>An attacker-supplied packet may not decide whether bean certifies. A dropped vote must leave
   * the tally exactly as it found it.
   */
  @Test
  @DisplayName("(−) an out-of-tolerance re-stamp must not suppress bean's own certification")
  void anOutOfToleranceReStampMustNotSuppressOwnCertification() {
    // {Q2:2_000_000 → seat 0, Q1:3_000_000 → seat 1, Q0:5_000_000 → seat 2} of 10_000_000, τ=3/4
    // ⇒ 7_500_000. bean is Q1: Q1+Q0 = 8_000_000 clears τ; Q0 alone (5_000_000) does not, so
    // bean's own bit is load-bearing.
    List<PoolStake> dist =
        List.of(
            new PoolStake(pool(20), 2_000_000),
            new PoolStake(pool(21), 3_000_000),
            new PoolStake(pool(22), 5_000_000));
    LeiosCommittee c = LeiosCommittee.select(dist, 1, 1);
    LeiosVoteTally tally = new LeiosVoteTally(c, keys(c), RB_HASH, 3, 4);

    assertTrue(tally.offerOwn(voteBy(pool(21), 1)), "bean's own vote, at its own seat");

    // The attack: pool(20)'s signature re-stamped onto seat 2 (5_000_000 vs 2_000_000 — far
    // outside the 1% tolerance, so it resolves UNRECOVERABLE).
    assertFalse(tally.offer(voteBy(pool(20), 2)), "the re-stamped vote is dropped, as it is today");

    assertTrue(tally.offer(voteBy(pool(22), 2)), "and the real seat-2 pool votes honestly");
    assertTrue(tally.hasQuorum(), "precondition: 8_000_000 of 10_000_000 clears τ");

    Optional<LeiosCert> cert = tally.certificate();
    assertTrue(
        cert.isPresent(),
        "bean must still certify: a packet any peer can forge may not veto certification");
    assertEquals(
        List.of(1, 2), cert.orElseThrow().voterIds(c.size()), "both honest signers keep their bit");
    assertTrue(
        LeiosVoteTally.verify(c, keys(c), RB_HASH, cert.orElseThrow(), 3, 4),
        "and what it emits verifies");
  }

  // -----------------------------------------------------------------------------------------
  // (+) the honest path is untouched
  // -----------------------------------------------------------------------------------------

  /** (+) Every pool voting at its own seat still counts, and the quorum still certifies. */
  @Test
  @DisplayName("(+) honest votes at their own seats still reach τ and certify")
  void honestVotesStillCertify() {
    LeiosCommittee c = committee();
    LeiosVoteTally tally = new LeiosVoteTally(c, keys(c), RB_HASH, 3, 4);

    for (int seat = 0; seat < c.size(); seat++) {
      byte[] poolId = c.member(seat).orElseThrow().poolId();
      assertTrue(tally.offer(voteBy(poolId, seat)), "the pool bean seats at " + seat + " votes");
    }
    assertEquals(4, tally.collectedCount(), "every honest vote counts");
    assertEquals(0, tally.invalidCount(), "and none of them looks invalid");
    assertTrue(tally.hasQuorum());

    LeiosCert cert = tally.certificate().orElseThrow(() -> new AssertionError("a cert assembles"));
    assertEquals(List.of(0, 1, 2, 3), cert.voterIds(c.size()), "every seat is named");
    assertTrue(LeiosVoteTally.verify(c, keys(c), RB_HASH, cert, 3, 4), "and the cert verifies");
  }
}
