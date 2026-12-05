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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.math.BigInteger;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Under {@link LeiosPrototype#W49} the ledger carries pool BLS keys uncompressed ({@code [bstr192,
 * bstr96]}, dijkstra.cddl {@code bls_key}, cardano-ledger #6290). The stake entry carries the
 * registered 192-byte key; committee seating compresses it to the 96-byte vote form ({@link
 * LeiosSeatCommittee#selectTopByCount(java.util.List, long, LeiosPrototype)}), and a 192-byte
 * non-point seats keyless there, as upstream's {@code mkLeiosCommittee} drops a bad key to {@code
 * SNothing} without shifting the seats. Off W49 a 192-byte slot is the wrong size.
 */
final class LeiosBlsStakeW49KeysTest {

  private static final BigInteger SECRET = BigInteger.valueOf(0x5eed_1234L);
  private static final BlsVote.PopDst W49_POP_DST = LeiosPopDst.forPrototype(LeiosPrototype.W49);

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  private static byte[] slot(byte[] pubKey, byte[] pop) {
    return new CborWriter().writeArrayHeader(2).writeBytes(pubKey).writeBytes(pop).toByteArray();
  }

  @Test
  void serializeAndCompressRoundTrip() {
    byte[] compressed = BlsVote.publicKey(SECRET);
    byte[] uncompressed = BlsVote.serializeG2PublicKey(compressed);
    assertEquals(BlsVote.UNCOMPRESSED_PUBLIC_KEY_SIZE, uncompressed.length);
    assertArrayEquals(compressed, BlsVote.compressG2PublicKey(uncompressed));
  }

  @Test
  void serializeAndCompressProofRoundTrip() {
    byte[] proof = BlsVote.possessionProof(SECRET, W49_POP_DST);
    byte[] uncompressed = BlsVote.serializeG1Point(proof);
    assertEquals(BlsVote.UNCOMPRESSED_POSSESSION_PROOF_SIZE, uncompressed.length);
    assertArrayEquals(proof, BlsVote.compressG1Point(uncompressed));
    assertTrue(
        BlsVote.verifyUncompressedPossessionProof(
            BlsVote.publicKey(SECRET), uncompressed, W49_POP_DST));
  }

  @Test
  void uncompressedSlotBecomesTheCompressedCommitteeKeyUnderW49() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    byte[] compressed = BlsVote.publicKey(SECRET);
    byte[] uncompressed = BlsVote.serializeG2PublicKey(compressed);
    byte[] pop = BlsVote.possessionProof(SECRET, W49_POP_DST);
    LeiosBlsStake stake =
        LeiosBlsStake.fromRegistration(
            new byte[28],
            100,
            1,
            1,
            Optional.of(slot(uncompressed, BlsVote.serializeG1Point(pop))));
    assertTrue(stake.hasRegisteredKey());
    assertArrayEquals(uncompressed, stake.blsPublicKey(), "the entry carries the registered key");
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.selectTopByCount(java.util.List.of(stake), 1, LeiosPrototype.W49);
    assertTrue(committee.seats().get(0).keyed());
    assertArrayEquals(
        compressed, committee.seats().get(0).verificationKey(), "the seat is the vote form");
  }

  @Test
  void uncompressedSlotIsMalformedOffW49() {
    byte[] compressed = BlsVote.publicKey(SECRET);
    byte[] pop = BlsVote.possessionProof(SECRET, W49_POP_DST);
    byte[] raw = slot(BlsVote.serializeG2PublicKey(compressed), BlsVote.serializeG1Point(pop));
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosBlsStake.fromRegistration(new byte[28], 100, 1, 1, Optional.of(raw)));
  }

  @Test
  void compressedProofIsMalformedUnderW49() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    byte[] compressed = BlsVote.publicKey(SECRET);
    byte[] pop = BlsVote.possessionProof(SECRET, W49_POP_DST);
    byte[] raw = slot(BlsVote.serializeG2PublicKey(compressed), pop);
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosBlsStake.fromRegistration(new byte[28], 100, 1, 1, Optional.of(raw)));
  }

  @Test
  void uncompressedNonPointSeatsKeylessUnderW49() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    byte[] pop = BlsVote.serializeG1Point(BlsVote.possessionProof(SECRET, W49_POP_DST));
    LeiosBlsStake stake =
        LeiosBlsStake.fromRegistration(
            new byte[28], 100, 1, 1, Optional.of(slot(new byte[192], pop)));
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.selectTopByCount(java.util.List.of(stake), 1, LeiosPrototype.W49);
    assertEquals(1, committee.size(), "a bad key never removes a seat");
    assertFalse(committee.seats().get(0).keyed(), "a non-point key seats keyless");
  }

  @Test
  void infinityProofIsRejected() {
    // The compressed infinity serializes; compressing it back must refuse it — upstream's
    // rawDecodeFixedSized rejects the point at infinity, and it would verify against anything.
    byte[] inf48 = new byte[BlsVote.SIGNATURE_SIZE];
    inf48[0] = (byte) 0xC0;
    byte[] inf96 = BlsVote.serializeG1Point(inf48);
    assertEquals(BlsVote.UNCOMPRESSED_POSSESSION_PROOF_SIZE, inf96.length);
    assertThrows(IllegalArgumentException.class, () -> BlsVote.compressG1Point(inf96));
  }

  @Test
  void uncompressedProofVerificationRejectsGarbage() {
    BlsVote.PopDst dst = W49_POP_DST;
    byte[] key = BlsVote.publicKey(SECRET);
    // Wrong sizes.
    assertFalse(BlsVote.verifyUncompressedPossessionProof(key, new byte[48], dst));
    assertFalse(BlsVote.verifyUncompressedPossessionProof(new byte[192], new byte[96], dst));
    // Not a point.
    assertFalse(BlsVote.verifyUncompressedPossessionProof(key, new byte[96], dst));
    // A proof for another key.
    byte[] other = BlsVote.serializeG1Point(BlsVote.possessionProof(BigInteger.valueOf(7), dst));
    assertFalse(BlsVote.verifyUncompressedPossessionProof(key, other, dst));
  }
}
