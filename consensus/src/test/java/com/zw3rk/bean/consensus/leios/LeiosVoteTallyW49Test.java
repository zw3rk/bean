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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Under {@link LeiosPrototype#W49} votes and certificates are signed over the raw 32-byte
 * announcing-RB hash (upstream {@code getSignableRepresentation = hashToBytes}, {@code
 * Voting.hs:661-667}), not the 34-byte CBOR preimage the pre-freeze wire uses. A 34-byte-preimage
 * signature must NOT verify under W49, and a raw-hash signature must NOT verify unarmed — the two
 * lines cannot cross-accept each other's votes.
 */
final class LeiosVoteTallyW49Test {

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  private static byte[] pid(int n) {
    byte[] b = new byte[28];
    b[0] = (byte) n;
    return b;
  }

  private static byte[] rbHash(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 29 + i);
    }
    return b;
  }

  /** stakes 100/200/300 (total 600) at τ=3/4. */
  private static LeiosCommittee committee() {
    return LeiosCommittee.select(
        List.of(new PoolStake(pid(1), 100), new PoolStake(pid(2), 200), new PoolStake(pid(3), 300)),
        1,
        1);
  }

  private static List<byte[]> keys(LeiosCommittee c) {
    List<byte[]> keys = new ArrayList<>();
    for (LeiosCommittee.Member m : c.members()) {
      keys.add(BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(m.poolId())));
    }
    return keys;
  }

  @Test
  void signableMessageIsRawUnderW49AndPreimageOtherwise() {
    byte[] rb = rbHash(1);
    byte[] pre = LeiosVoteTally.signableMessage(rb);
    assertTrue(pre.length == 34 && pre[0] == (byte) 0x58 && pre[1] == (byte) 0x20,
        "unarmed: the 34-byte preimage");
    LeiosPrototype.arm(LeiosPrototype.W49);
    assertArrayEquals(rb, LeiosVoteTally.signableMessage(rb), "W49: the raw hash");
  }

  @Test
  void rawVotesVerifyUnderW49AndPreimageVotesDoNot() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    byte[] rb = rbHash(2);
    LeiosVoteTally tally = new LeiosVoteTally(c, k, rb, 3, 4);

    BigInteger sk1 = BlsVote.demoVoteSecretKeyFromPoolId(c.member(1).orElseThrow().poolId());
    BigInteger sk2 = BlsVote.demoVoteSecretKeyFromPoolId(c.member(2).orElseThrow().poolId());
    // Voters {1,2} = 500/600 ≥ 3/4: quorum with two raw-hash votes.
    assertTrue(
        tally.offer(new CastVote(rb, 1, BlsVote.signDemoVote(sk1, rb))), "raw vote accepted");
    assertTrue(
        tally.offer(new CastVote(rb, 2, BlsVote.signDemoVote(sk2, rb))), "raw vote accepted");
    assertTrue(tally.hasQuorum());

    // The same seats' preimage signatures are foreign messages under W49.
    LeiosCommittee c2 = committee();
    LeiosVoteTally tally2 = new LeiosVoteTally(c2, keys(c2), rb, 3, 4);
    assertFalse(
        tally2.offer(new CastVote(rb, 1, BlsVote.signDemoVote(sk1, LeiosVoteTally.preimage(rb)))),
        "preimage vote refused under W49");
    assertFalse(tally2.hasQuorum());

    // The certificate verifies over the raw message.
    Optional<LeiosCert> cert = tally.certificate();
    assertTrue(cert.isPresent());
    assertTrue(LeiosVoteTally.verify(c, k, rb, cert.get(), 3, 4));
  }

  @Test
  void rawVotesDoNotVerifyUnarmed() {
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    byte[] rb = rbHash(3);
    LeiosVoteTally tally = new LeiosVoteTally(c, k, rb, 1, 1);
    BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(c.member(0).orElseThrow().poolId());
    assertFalse(
        tally.offer(new CastVote(rb, 0, BlsVote.signDemoVote(sk, rb))),
        "raw vote refused off W49");
  }
}
