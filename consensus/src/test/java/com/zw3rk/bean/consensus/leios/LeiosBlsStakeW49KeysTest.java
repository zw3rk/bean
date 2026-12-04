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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.math.BigInteger;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Under {@link LeiosPrototype#W49} the ledger carries pool BLS keys uncompressed ({@code
 * [bstr192, bstr48]}, dijkstra.cddl {@code bls_key}, cardano-ledger #6304). Committee construction
 * compresses the 192-byte form back to the 96-byte point before any key use; off W49 a 192-byte
 * slot is malformed, and a 192-byte non-point stays malformed under W49.
 */
final class LeiosBlsStakeW49KeysTest {

  private static final BigInteger SECRET = BigInteger.valueOf(0x5eed_1234L);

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
  void uncompressedSlotBecomesTheCompressedCommitteeKeyUnderW49() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    byte[] compressed = BlsVote.publicKey(SECRET);
    byte[] pop = BlsVote.possessionProof(SECRET, BlsVote.activePopDst());
    LeiosBlsStake stake =
        LeiosBlsStake.fromRegistration(
            new byte[28], 100, 1, 1,
            Optional.of(slot(BlsVote.serializeG2PublicKey(compressed), pop)));
    assertTrue(stake.hasRegisteredKey());
    assertArrayEquals(compressed, stake.blsPublicKey());
  }

  @Test
  void uncompressedSlotIsMalformedOffW49() {
    byte[] compressed = BlsVote.publicKey(SECRET);
    byte[] pop = BlsVote.possessionProof(SECRET, BlsVote.activePopDst());
    byte[] raw = slot(BlsVote.serializeG2PublicKey(compressed), pop);
    assertThrows(
        CborException.class,
        () -> LeiosBlsStake.fromRegistration(new byte[28], 100, 1, 1, Optional.of(raw)));
  }

  @Test
  void uncompressedNonPointIsMalformedUnderW49() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    byte[] pop = BlsVote.possessionProof(SECRET, BlsVote.activePopDst());
    byte[] raw = slot(new byte[192], pop);
    assertThrows(
        CborException.class,
        () -> LeiosBlsStake.fromRegistration(new byte[28], 100, 1, 1, Optional.of(raw)));
  }
}
