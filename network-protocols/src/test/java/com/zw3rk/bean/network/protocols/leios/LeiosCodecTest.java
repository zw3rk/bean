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

  @Test
  void endorserBlockRejectsDeclaredReferenceCountAboveThePinnedEbBudget() {
    assertEquals(13_888, EndorserBlock.MAX_REFERENCES);
    byte[] tinyHugeMap = new CborWriter().writeMapHeader(13_889).toByteArray();
    CborException ex = assertThrows(CborException.class, () -> EndorserBlock.decode(tinyHugeMap));
    assertTrue(ex.getMessage().contains("reference limit"), ex.getMessage());
  }

  @Test
  void endorserBlockAcceptsTheExactPinnedEbBudget() {
    CborWriter encoded = new CborWriter().writeMapHeader(13_888);
    for (int i = 0; i < 13_888; i++) {
      encoded.writeBytes(hash32(i)).writeUInt(1);
    }
    assertEquals(13_888, EndorserBlock.decode(encoded.toByteArray()).referenceCount());
  }

  @Test
  void endorserBlockTransactionIdsMustBeExactly32Bytes() {
    for (int length : new int[] {31, 33}) {
      byte[] malformed =
          new CborWriter()
              .writeMapHeader(1)
              .writeBytes(new byte[length])
              .writeUInt(1)
              .toByteArray();
      CborException ex = assertThrows(CborException.class, () -> EndorserBlock.decode(malformed));
      assertTrue(ex.getMessage().contains("32 bytes"), ex.getMessage());
    }

    EndorserBlock exact =
        EndorserBlock.decode(
            new CborWriter().writeMapHeader(1).writeBytes(new byte[32]).writeUInt(1).toByteArray());
    assertEquals(32, exact.references().getFirst().txHash().length);
  }

  // ---- LeiosVote ------------------------------------------------------------

  @Test
  void persistentVoteRoundTrips() {
    LeiosVote v = new LeiosVote.Persistent(new byte[8], 17, hash32(9), new byte[48]);
    LeiosVote back = LeiosVote.decode(v.encode());
    assertEquals(v, back);
    assertTrue(back instanceof LeiosVote.Persistent);
    assertEquals(17, ((LeiosVote.Persistent) back).persistentVoterId());
    assertArrayEquals(hash32(9), back.ebHash());
  }

  @Test
  void nonPersistentVoteRoundTrips() {
    LeiosVote v =
        new LeiosVote.NonPersistent(
            new byte[8], new byte[28], new byte[48], hash32(9), new byte[48]);
    LeiosVote back = LeiosVote.decode(v.encode());
    assertEquals(v, back);
    assertTrue(back instanceof LeiosVote.NonPersistent);
  }

  @Test
  void voteRejectsUnknownVariantTag() {
    byte[] bad =
        new CborWriter()
            .writeArrayHeader(5)
            .writeUInt(7) // not 0 or 1
            .writeBytes(new byte[8])
            .writeUInt(0)
            .writeBytes(hash32(1))
            .writeBytes(new byte[48])
            .toByteArray();
    assertThrows(CborException.class, () -> LeiosVote.decode(bad));
  }

  @Test
  void voteRejectsWrongArity() {
    byte[] bad =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeBytes(new byte[8])
            .writeUInt(2)
            .toByteArray();
    assertThrows(CborException.class, () -> LeiosVote.decode(bad));
  }

  // ---- LeiosCertificate (CIP-0164 Appendix B) -------------------------------

  @Test
  void certificateRoundTrips() {
    LeiosCertificate cert =
        new LeiosCertificate(
            new byte[8],
            hash32(4),
            List.of(1, 2, 100),
            List.of(new LeiosCertificate.NonPersistentSigner(new byte[28], new byte[48])),
            new byte[48]);
    LeiosCertificate back = LeiosCertificate.decode(cert.encode());
    assertEquals(cert, back);
    assertEquals(List.of(1, 2, 100), back.persistentVoters());
    assertEquals(1, back.nonpersistentVoters().size());
  }

  @Test
  void certificateRejectsBadSizes() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosCertificate(new byte[8], hash32(4), List.of(0), List.of(), new byte[0]));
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
