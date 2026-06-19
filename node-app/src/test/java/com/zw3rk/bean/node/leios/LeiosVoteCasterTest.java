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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.sodium.Bls12381;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The Level 2 vote-casting policy on the live prototype wire: a {@link LeiosVoteCaster} BLS-signs a
 * committee vote with the demo scheme ({@link BlsVote#signDemoVote}, IETF POP DST, no augmentation)
 * over the prototype's signable message {@code CBOR(slot) ‖ CBOR_bytes(ebHash)}, and emits a {@link
 * DemoLeiosNotify.Vote}. Asserts the cast vote (a) verifies under the caster's own key via {@link
 * BlsVote#verifyDemoVote}, (b) is a valid prime-order G1 point (the structural check the live relay
 * applies), (c) is cast at most once per EB, (d) binds to its exact (slot, eb_hash), and (e) that
 * {@link LeiosVoteCaster#fromPoolId} derives the key exactly as the prototype does.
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
        BlsVote.verifyDemoVote(
            caster.publicKey(), LeiosVoteCaster.signableMessage(slot, eb), vote.signature()),
        "bean's own vote must verify under its voting public key");
  }

  @Test
  void signableMessageIsCborSlotThenCborBytesEbHash() {
    // The prototype's getSignableRepresentation = encode slotNo <> encodeBytes ebHash. For slot 1
    // (CBOR uint 0x01) and a 32-byte hash (CBOR bytes 0x5820 ‖ hash) the message is a flat concat —
    // NOT a CBOR array, NOT a fixed-width slot.
    byte[] eb = ebHash(1);
    byte[] msg = LeiosVoteCaster.signableMessage(1, eb);
    byte[] expected = new byte[1 + 2 + 32];
    expected[0] = 0x01; // CBOR uint 1
    expected[1] = (byte) 0x58; // CBOR bytes, 1-byte length follows
    expected[2] = (byte) 0x20; // length 32
    System.arraycopy(eb, 0, expected, 3, 32);
    assertArrayEquals(expected, msg);
  }

  @Test
  void fromPoolIdDerivesTheKeyLikeThePrototype() {
    // The prototype derives the vote key from the pool id (cold-key hash): pad to 32, BE int mod r.
    byte[] poolId = new byte[28];
    for (int i = 0; i < 28; i++) {
      poolId[i] = (byte) (i + 1);
    }
    LeiosVoteCaster caster = LeiosVoteCaster.fromPoolId(poolId, 3);
    BigInteger expectedSk = BlsVote.demoVoteSecretKeyFromPoolId(poolId);
    assertArrayEquals(
        BlsVote.publicKey(expectedSk),
        caster.publicKey(),
        "fromPoolId's key must equal demoVoteSecretKeyFromPoolId(poolId)");
    // And a vote it casts verifies under that derived key.
    DemoLeiosNotify.Vote v = caster.castFor(77, ebHash(9)).orElseThrow();
    assertTrue(
        BlsVote.verifyDemoVote(
            caster.publicKey(), LeiosVoteCaster.signableMessage(77, ebHash(9)), v.signature()));
  }

  @Test
  void castVoteSignatureIsAValidG1Point() {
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

    assertFalse(
        BlsVote.verifyDemoVote(
            caster.publicKey(), LeiosVoteCaster.signableMessage(slot, ebHash(7)), vote.signature()),
        "vote must not verify against a different EB hash");
    assertFalse(
        BlsVote.verifyDemoVote(
            caster.publicKey(), LeiosVoteCaster.signableMessage(slot + 1, eb), vote.signature()),
        "vote must not verify against a different slot");
  }

  @Test
  void voterIdMustBeAWord16() {
    assertThrows(IllegalArgumentException.class, () -> new LeiosVoteCaster(SK, -1));
    assertThrows(IllegalArgumentException.class, () -> new LeiosVoteCaster(SK, 0x10000));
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
    assertNotEquals(
        HexFormat.of().formatHex(BlsVote.publicKey(otherSk)),
        HexFormat.of().formatHex(ours.publicKey()));
    assertFalse(
        BlsVote.verifyDemoVote(
            BlsVote.publicKey(otherSk),
            LeiosVoteCaster.signableMessage(slot, eb),
            vote.signature()),
        "a vote must not verify under another member's public key");
  }
}
