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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Bls12381;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The Level 2 vote-casting policy: a {@link LeiosVoteCaster} signs a BLS committee vote over the
 * bound {@code slot ‖ eb_hash} message and emits a wire {@link DemoLeiosNotify.Vote}. Asserts the
 * cast vote (a) verifies under the caster's own public key, (b) is a valid prime-order G1 point
 * (the structural check the live relay applies), (c) is cast at most once per EB (no equivocation),
 * and (d) binds to its exact (slot, eb_hash) so it cannot be replayed against a different EB.
 */
final class LeiosVoteCasterTest {

  private static final BigInteger SK = BlsVote.secretKeyFromSeed("bean-leios-voter".getBytes());
  private static final int VOTER_ID = 7;

  private static byte[] ebHash(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 31 + i);
    }
    return b;
  }

  @Test
  void castVoteVerifiesUnderTheCastersOwnKey() {
    LeiosVoteCaster caster = new LeiosVoteCaster(SK, VOTER_ID);
    long slot = 4242;
    byte[] eb = ebHash(1);

    DemoLeiosNotify.Vote vote = caster.castFor(slot, eb).orElseThrow();
    assertEquals(slot, vote.slot());
    assertEquals(VOTER_ID, vote.voterId());
    assertEquals(BlsVote.SIGNATURE_SIZE, vote.signature().length, "48-byte BLS G1 min-sig");

    assertTrue(
        BlsVote.verify(caster.publicKey(), LeiosVote.signingMessage(slot, eb), vote.signature()),
        "bean's own vote must verify under its voting public key");
  }

  @Test
  void castVoteSignatureIsAValidG1Point() {
    // Exactly the structural check the live testnet relay applies to a vote (LeiosVoteIT): the
    // signature uncompresses as an on-curve, prime-order G1 point.
    DemoLeiosNotify.Vote vote =
        new LeiosVoteCaster(SK, VOTER_ID).castFor(99, ebHash(2)).orElseThrow();
    Bls12381.g1Uncompress(vote.signature()); // throws if not a valid subgroup point
  }

  @Test
  void atMostOneVotePerEb() {
    LeiosVoteCaster caster = new LeiosVoteCaster(SK, VOTER_ID);
    byte[] eb = ebHash(3);

    assertTrue(caster.castFor(10, eb).isPresent(), "first vote for an EB is cast");
    assertTrue(caster.castFor(10, eb).isEmpty(), "second vote for the same EB is suppressed");
    // Even a different slot for the same EB hash must not produce a second vote (no equivocation).
    assertTrue(caster.castFor(11, eb).isEmpty(), "re-offer at another slot does not re-cast");
  }

  @Test
  void distinctEbsEachGetAVote() {
    LeiosVoteCaster caster = new LeiosVoteCaster(SK, VOTER_ID);
    Optional<DemoLeiosNotify.Vote> a = caster.castFor(10, ebHash(4));
    Optional<DemoLeiosNotify.Vote> b = caster.castFor(10, ebHash(5));
    assertTrue(a.isPresent() && b.isPresent());
    assertFalse(
        Arrays.equals(a.get().signature(), b.get().signature()),
        "votes over different EBs have different signatures");
  }

  @Test
  void voteIsBoundToItsExactEbAndSlot() {
    LeiosVoteCaster caster = new LeiosVoteCaster(SK, VOTER_ID);
    long slot = 500;
    byte[] eb = ebHash(6);
    DemoLeiosNotify.Vote vote = caster.castFor(slot, eb).orElseThrow();

    // The same signature must NOT verify against a different EB or a different slot.
    assertFalse(
        BlsVote.verify(
            caster.publicKey(), LeiosVote.signingMessage(slot, ebHash(7)), vote.signature()),
        "vote must not verify against a different EB hash");
    assertFalse(
        BlsVote.verify(
            caster.publicKey(), LeiosVote.signingMessage(slot + 1, eb), vote.signature()),
        "vote must not verify against a different slot");
  }

  @Test
  void voterIdMustBeAWord16() {
    assertThrows(IllegalArgumentException.class, () -> new LeiosVoteCaster(SK, -1));
    assertThrows(IllegalArgumentException.class, () -> new LeiosVoteCaster(SK, 0x10000));
    // The boundary values are accepted.
    assertEquals(0, new LeiosVoteCaster(SK, 0).voterId());
    assertEquals(0xFFFF, new LeiosVoteCaster(SK, 0xFFFF).voterId());
  }

  @Test
  void differentKeysProduceDifferentlyVerifyingVotes() {
    BigInteger otherSk = BlsVote.secretKeyFromSeed("a-different-voter".getBytes());
    LeiosVoteCaster ours = new LeiosVoteCaster(SK, VOTER_ID);
    long slot = 1;
    byte[] eb = ebHash(8);
    DemoLeiosNotify.Vote vote = ours.castFor(slot, eb).orElseThrow();
    // Our vote must not verify under a different committee member's key.
    assertNotEquals(
        java.util.HexFormat.of().formatHex(BlsVote.publicKey(otherSk)),
        java.util.HexFormat.of().formatHex(ours.publicKey()));
    assertFalse(
        BlsVote.verify(
            BlsVote.publicKey(otherSk), LeiosVote.signingMessage(slot, eb), vote.signature()),
        "a vote must not verify under another member's public key");
  }
}
