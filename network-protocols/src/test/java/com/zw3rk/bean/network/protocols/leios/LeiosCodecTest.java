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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Round-trip (positive) + malformed-input (negative) tests for the Linear Leios (CIP-0164) wire
 * value types (M8.0). The byte formats are pre-freeze, so these assert self-consistency
 * (encode∘decode = id) and the bean conventions — not byte-exactness against upstream, which is
 * added as golden vectors at the CDDL freeze (see {@code lode/plan/leios-implementation.md} §8).
 */
final class LeiosCodecTest {

  private static byte[] hash32(int seed) {
    byte[] h = new byte[32];
    for (int i = 0; i < 32; i++) {
      h[i] = (byte) (seed * 31 + i);
    }
    return h;
  }

  // ---- EndorserBlock --------------------------------------------------------

  @Test
  void endorserBlockRoundTripsWithReferences() {
    EndorserBlock eb =
        new EndorserBlock(
            List.of(
                new EndorserBlock.TxRef(hash32(1), 256),
                new EndorserBlock.TxRef(hash32(2), 1024),
                new EndorserBlock.TxRef(hash32(3), 16_777_216L)));
    EndorserBlock back = EndorserBlock.decode(eb.encode());
    assertEquals(eb, back);
    assertEquals(3, back.referenceCount());
    assertEquals(256 + 1024 + 16_777_216L, back.totalTxBytes());
  }

  @Test
  void emptyEndorserBlockRoundTrips() {
    EndorserBlock eb = new EndorserBlock(List.of());
    EndorserBlock back = EndorserBlock.decode(eb.encode());
    assertEquals(0, back.referenceCount());
    assertEquals(0, back.totalTxBytes());
  }

  @Test
  void endorserBlockIdIsStableAndContentAddressed() {
    EndorserBlock a = new EndorserBlock(List.of(new EndorserBlock.TxRef(hash32(7), 42)));
    EndorserBlock b = new EndorserBlock(List.of(new EndorserBlock.TxRef(hash32(7), 42)));
    EndorserBlock c = new EndorserBlock(List.of(new EndorserBlock.TxRef(hash32(7), 43)));
    assertEquals(32, a.id().length);
    assertArrayEquals(a.id(), b.id());
    assertFalse(Arrays.equals(a.id(), c.id()));
  }

  @Test
  void endorserBlockRejectsIndefiniteMap() {
    byte[] bad = new CborWriter().beginIndefiniteMap().writeBreak().toByteArray();
    assertThrows(CborException.class, () -> EndorserBlock.decode(bad));
  }

  @Test
  void endorserBlockRejectsTruncatedInput() {
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(hash32(1), 1)));
    byte[] full = eb.encode();
    byte[] truncated = Arrays.copyOf(full, full.length - 1);
    assertThrows(RuntimeException.class, () -> EndorserBlock.decode(truncated));
  }

  // ---- LeiosVote ------------------------------------------------------------

  @Test
  void voteRoundTrips() {
    LeiosVote v = new LeiosVote(123_456L, hash32(9), 17, new byte[] {1, 2, 3, 4, 5});
    LeiosVote back = LeiosVote.decode(v.encode());
    assertEquals(v, back);
    assertEquals(123_456L, back.slotNo());
    assertEquals(17, back.voterId());
  }

  @Test
  void voteSigningMessageIsBigEndianSlotThenHash() {
    byte[] eb = hash32(5);
    byte[] msg = LeiosVote.signingMessage(0x0102030405060708L, eb);
    assertEquals(8 + 32, msg.length);
    assertArrayEquals(
        new byte[] {0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08}, Arrays.copyOfRange(msg, 0, 8));
    assertArrayEquals(eb, Arrays.copyOfRange(msg, 8, msg.length));
  }

  @Test
  void voteRejectsWrongArity() {
    byte[] bad =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(1)
            .writeBytes(hash32(1))
            .writeUInt(2)
            .toByteArray();
    assertThrows(CborException.class, () -> LeiosVote.decode(bad));
  }

  // ---- LeiosCertificate -----------------------------------------------------

  @Test
  void certificateBitfieldTracksSigners() {
    LeiosCertificate cert =
        LeiosCertificate.fromSigners(List.of(0, 3, 8, 15), 16, new byte[] {(byte) 0xAB});
    assertEquals(List.of(0, 3, 8, 15), cert.signerIndices());
    assertEquals(4, cert.signerCount());
    assertTrue(cert.hasSigner(0));
    assertTrue(cert.hasSigner(15));
    assertFalse(cert.hasSigner(1));
    assertFalse(cert.hasSigner(16));
    // ⌈16/8⌉ = 2 bytes of bitfield.
    assertEquals(2, cert.signerBitfield().length);
  }

  @Test
  void certificateRoundTrips() {
    LeiosCertificate cert = LeiosCertificate.fromSigners(List.of(1, 2, 100), 128, hash32(4));
    LeiosCertificate back = LeiosCertificate.decode(cert.encode());
    assertEquals(cert, back);
    assertEquals(List.of(1, 2, 100), back.signerIndices());
  }

  @Test
  void certificateRejectsOutOfRangeSigner() {
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosCertificate.fromSigners(List.of(20), 16, new byte[0]));
  }

  @Test
  void certificateRejectsWrongArity() {
    byte[] bad = new CborWriter().writeArrayHeader(1).writeBytes(new byte[] {1}).toByteArray();
    assertThrows(CborException.class, () -> LeiosCertificate.decode(bad));
  }

  // ---- LeiosRbFields --------------------------------------------------------

  @Test
  void rbFieldsNoneAnnouncesNothing() {
    LeiosRbFields none = LeiosRbFields.none();
    assertFalse(none.announcesEb());
    assertFalse(none.certifiedEb());
    assertEquals(0L, none.announcedEbSize());
  }

  @Test
  void rbFieldsAnnouncingCarriesHashAndSize() {
    byte[] eb = hash32(2);
    LeiosRbFields f = LeiosRbFields.announcing(eb, 10_000_000L, true);
    assertTrue(f.announcesEb());
    assertTrue(f.certifiedEb());
    assertArrayEquals(eb, f.announcedEb().orElseThrow());
    assertEquals(10_000_000L, f.announcedEbSize());
    assertEquals(f, LeiosRbFields.announcing(hash32(2), 10_000_000L, true));
    assertNotEquals(f, LeiosRbFields.announcing(hash32(2), 10_000_001L, true));
  }

  @Test
  void rbFieldsRejectSizeWithoutHash() {
    assertThrows(
        IllegalArgumentException.class, () -> new LeiosRbFields(Optional.empty(), 5, false));
  }

  @Test
  void rbFieldsRejectSizeBeyondUint32() {
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosRbFields.announcing(hash32(1), LeiosRbFields.MAX_EB_SIZE + 1, false));
  }
}
