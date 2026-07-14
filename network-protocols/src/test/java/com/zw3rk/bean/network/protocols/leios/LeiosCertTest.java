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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The Musashi-respin on-chain {@code leios_certificate = [signers: bytes, aggregated_signature:
 * bytes .size 48]} ({@code dijkstra.cddl:897-904}) and its MSB-first signers bitfield ({@code
 * Cardano.Crypto.Leios}): exactly {@code ⌈committeeSize/8⌉} bytes, voter {@code i} ↔ bit {@code
 * 7-(i mod 8)} of byte {@code i div 8}. Golden vectors for committee sizes 5/8/9 (byte lengths
 * 1/1/2) and bit positions, plus the encode/decode round-trip.
 */
final class LeiosCertTest {

  private static byte[] sig48(int seed) {
    byte[] b = new byte[48];
    for (int i = 0; i < 48; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  // ---- bitfield golden vectors -----------------------------------------------------------------

  @Test
  void bitfieldLengthIsCeilCommitteeSizeOver8() {
    assertEquals(1, LeiosCert.bitfieldLength(5));
    assertEquals(1, LeiosCert.bitfieldLength(8));
    assertEquals(2, LeiosCert.bitfieldLength(9));
    assertEquals(1, LeiosCert.bitfieldLength(1));
    assertEquals(2, LeiosCert.bitfieldLength(16));
    assertEquals(3, LeiosCert.bitfieldLength(17));
  }

  @Test
  void bitfieldGoldenVectorsMsbFirst() {
    // committee size 5, voters {0} → bit 7 of byte 0 = 0x80.
    assertArrayEquals(new byte[] {(byte) 0x80}, LeiosCert.bitfield(5, List.of(0)));
    // committee size 5, voters {0,2,4} → bits 7,5,3 = 0b10101000 = 0xA8.
    assertArrayEquals(new byte[] {(byte) 0xA8}, LeiosCert.bitfield(5, List.of(0, 2, 4)));
    // committee size 8, voters {7} → bit 0 of byte 0 = 0x01.
    assertArrayEquals(new byte[] {0x01}, LeiosCert.bitfield(8, List.of(7)));
    // committee size 9, voters {8} → 2 bytes; bit 7 of byte 1 = 00 80.
    assertArrayEquals(new byte[] {0x00, (byte) 0x80}, LeiosCert.bitfield(9, List.of(8)));
    // committee size 9, voters {0,8} → 80 80.
    assertArrayEquals(new byte[] {(byte) 0x80, (byte) 0x80}, LeiosCert.bitfield(9, List.of(0, 8)));
    // committee size 9, all voters → FF 80.
    assertArrayEquals(
        new byte[] {(byte) 0xFF, (byte) 0x80},
        LeiosCert.bitfield(9, List.of(0, 1, 2, 3, 4, 5, 6, 7, 8)));
  }

  @Test
  void bitfieldRejectsOutOfRangeVoters() {
    assertThrows(IllegalArgumentException.class, () -> LeiosCert.bitfield(5, List.of(5)));
    assertThrows(IllegalArgumentException.class, () -> LeiosCert.bitfield(5, List.of(-1)));
  }

  @Test
  void voterIdsRoundTripThroughTheBitfield() {
    List<Integer> voters = List.of(1, 3, 8);
    LeiosCert cert = new LeiosCert(LeiosCert.bitfield(9, voters), sig48(1));
    assertEquals(voters, cert.voterIds(9));
    assertTrue(cert.bitfieldSizedFor(9), "2 bytes for a 9-seat committee");
    assertFalse(cert.bitfieldSizedFor(8), "an 8-seat committee needs exactly 1 byte");
    assertFalse(cert.bitfieldSizedFor(17), "a 17-seat committee needs exactly 3 bytes");
  }

  @Test
  void paddingBitsBeyondTheCommitteeAreIgnoredOnRead() {
    // Upstream verifyLeiosCert filters bitfield members to globalIx < committeeSize — stray set
    // padding bits inside the last byte do not name voters.
    LeiosCert cert = new LeiosCert(new byte[] {(byte) 0xFF}, sig48(2)); // all 8 bits set
    assertEquals(List.of(0, 1, 2, 3, 4), cert.voterIds(5), "bits 5..7 are padding for size 5");
  }

  // ---- wire encoding ----------------------------------------------------------------------------

  @Test
  void encodesToTheCddlTwoElementArrayAndRoundTrips() {
    byte[] signers = LeiosCert.bitfield(9, List.of(0, 8));
    LeiosCert cert = new LeiosCert(signers, sig48(3));
    byte[] encoded = cert.encode();
    // [bytes(2), bytes(48)] = 82 42 80 80 58 30 ‖ sig.
    assertEquals((byte) 0x82, encoded[0], "2-element array");
    assertEquals((byte) 0x42, encoded[1], "2-byte signers bitfield");
    assertEquals((byte) 0x80, encoded[2]);
    assertEquals((byte) 0x80, encoded[3]);
    assertEquals((byte) 0x58, encoded[4], "48-byte signature");
    assertEquals((byte) 0x30, encoded[5]);
    assertEquals(6 + 48, encoded.length);

    LeiosCert back = LeiosCert.decode(encoded);
    assertArrayEquals(signers, back.signers());
    assertArrayEquals(sig48(3), back.aggregatedSignature());
    assertEquals(cert, back);
  }

  @Test
  void rejectsMalformedCerts() {
    assertThrows(IllegalArgumentException.class, () -> new LeiosCert(new byte[0], sig48(1)));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosCert(new byte[] {(byte) 0x80}, new byte[47]));
    // A 3-element array is not a leios_certificate.
    assertThrows(
        RuntimeException.class,
        () ->
            LeiosCert.decode(
                new com.zw3rk.bean.cbor.CborWriter()
                    .writeArrayHeader(3)
                    .writeBytes(new byte[] {1})
                    .writeBytes(sig48(1))
                    .writeUInt(0)
                    .toByteArray()));
  }
}
