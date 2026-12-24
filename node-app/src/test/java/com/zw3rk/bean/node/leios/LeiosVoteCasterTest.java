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
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The Level 2 vote-casting policy on the live respin wire (magic-164, prototype-2026w27): a {@link
 * LeiosVoteCaster} BLS-signs a committee vote with the demo scheme ({@link BlsVote#signDemoVote},
 * IETF POP DST, no augmentation) over the respin's <b>34-byte</b> signable message {@code 0x58 0x20
 * ‖ announcing_rb_hash(32)} (the CBOR bytes-encoding of the RB header hash), and emits a {@link
 * DemoLeiosNotify.Vote} {@code [rbHash, voterId, sig48]}. Asserts the cast vote (a) verifies under
 * the caster's own key via {@link BlsVote#verifyDemoVote} over the exact 34-byte preimage, (b) is a
 * valid prime-order G1 point (the structural check the live relay applies), (c) is cast at most
 * once per announcing RB, (d) binds to its exact RB hash, and (e) that {@link
 * LeiosVoteCaster#fromPoolId} derives the key exactly as the prototype does.
 */
final class LeiosVoteCasterTest {

  @BeforeEach
  void armPrototype() {
    // fromPoolId refuses while no generation is armed; arm explicitly instead of leaking.
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W42);
  }

  @AfterEach
  void disarmPrototype() {
    LeiosPrototype.resetForTesting();
  }

  private static final BigInteger SK = BlsVote.secretKeyFromSeed("bean-leios-voter".getBytes());
  private static final int VOTER_ID = 7;

  private static byte[] rbHash(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 31 + i);
    }
    return b;
  }

  @Test
  void castVoteVerifiesUnderTheCastersOwnKeyOverThe34BytePreimage() {
    LeiosVoteCaster caster = new LeiosVoteCaster(SK, VOTER_ID);
    byte[] rb = rbHash(1);

    DemoLeiosNotify.Vote vote = caster.castFor(rb).orElseThrow();
    assertArrayEquals(rb, vote.rbHash());
    assertEquals(VOTER_ID, vote.voterId());
    assertEquals(BlsVote.SIGNATURE_SIZE, vote.signature().length, "48-byte BLS G1 min-sig");

    // The exact 34-byte preimage: 0x58 0x20 ‖ rbHash — verify over precisely these bytes.
    byte[] preimage = new byte[34];
    preimage[0] = (byte) 0x58;
    preimage[1] = (byte) 0x20;
    System.arraycopy(rb, 0, preimage, 2, 32);
    assertTrue(
        BlsVote.verifyDemoVote(caster.publicKey(), preimage, vote.signature()),
        "bean's own vote must verify under its voting public key over the exact 34-byte preimage");
  }

  @Test
  void signableMessageIsTheCborBytesEncodingOfTheRbHash() {
    // The respin's SignableRepresentation RbHash = toStrictByteString (encodeBytes rbHash): exactly
    // 34 bytes 0x58 0x20 ‖ rb_header_hash(32). NOT a CBOR array, no slot, no EB hash.
    byte[] rb = rbHash(1);
    byte[] msg = LeiosVoteCaster.signableMessage(rb);
    assertEquals(34, msg.length, "the preimage is exactly 34 bytes");
    byte[] expected = new byte[34];
    expected[0] = (byte) 0x58; // CBOR bytes, 1-byte length follows
    expected[1] = (byte) 0x20; // length 32
    System.arraycopy(rb, 0, expected, 2, 32);
    assertArrayEquals(expected, msg);
  }

  @Test
  void signableMessageRejectsANon32ByteHash() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosVoteCaster(SK, VOTER_ID).castFor(new byte[16]));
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
    // And a vote it casts verifies under that derived key over the exact 34-byte preimage.
    DemoLeiosNotify.Vote v = caster.castFor(rbHash(9)).orElseThrow();
    assertTrue(
        BlsVote.verifyDemoVote(
            caster.publicKey(), LeiosVoteCaster.signableMessage(rbHash(9)), v.signature()));
  }

  @Test
  void castVoteSignatureIsAValidG1Point() {
    DemoLeiosNotify.Vote vote = new LeiosVoteCaster(SK, VOTER_ID).castFor(rbHash(2)).orElseThrow();
    Bls12381.g1Uncompress(vote.signature()); // throws if not a valid subgroup point
  }

  @Test
  void atMostOneVotePerAnnouncingRb() {
    LeiosVoteCaster caster = new LeiosVoteCaster(SK, VOTER_ID);
    byte[] rb = rbHash(3);

    assertTrue(caster.castFor(rb).isPresent(), "first vote for an announcing RB is cast");
    assertTrue(caster.castFor(rb).isEmpty(), "second vote for the same RB is suppressed");
    assertTrue(caster.castFor(rb.clone()).isEmpty(), "a re-offered copy does not re-cast");
  }

  @Test
  void distinctAnnouncingRbsEachGetAVote() {
    LeiosVoteCaster caster = new LeiosVoteCaster(SK, VOTER_ID);
    Optional<DemoLeiosNotify.Vote> a = caster.castFor(rbHash(4));
    Optional<DemoLeiosNotify.Vote> b = caster.castFor(rbHash(5));
    assertTrue(a.isPresent() && b.isPresent());
    assertFalse(
        Arrays.equals(a.get().signature(), b.get().signature()),
        "votes over different announcing RBs have different signatures");
  }

  @Test
  void voteIsBoundToItsExactRbHash() {
    LeiosVoteCaster caster = new LeiosVoteCaster(SK, VOTER_ID);
    byte[] rb = rbHash(6);
    DemoLeiosNotify.Vote vote = caster.castFor(rb).orElseThrow();

    assertFalse(
        BlsVote.verifyDemoVote(
            caster.publicKey(), LeiosVoteCaster.signableMessage(rbHash(7)), vote.signature()),
        "vote must not verify against a different announcing RB hash");
    byte[] flipped = rb.clone();
    flipped[0] ^= 0x01;
    assertFalse(
        BlsVote.verifyDemoVote(
            caster.publicKey(), LeiosVoteCaster.signableMessage(flipped), vote.signature()),
        "vote must not verify against a single-bit-flipped RB hash");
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
    byte[] rb = rbHash(8);
    DemoLeiosNotify.Vote vote = ours.castFor(rb).orElseThrow();
    assertNotEquals(
        HexFormat.of().formatHex(BlsVote.publicKey(otherSk)),
        HexFormat.of().formatHex(ours.publicKey()));
    assertFalse(
        BlsVote.verifyDemoVote(
            BlsVote.publicKey(otherSk), LeiosVoteCaster.signableMessage(rb), vote.signature()),
        "a vote must not verify under another member's public key");
  }
}
