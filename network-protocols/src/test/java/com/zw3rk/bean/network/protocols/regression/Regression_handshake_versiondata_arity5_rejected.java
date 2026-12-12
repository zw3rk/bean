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
package com.zw3rk.bean.network.protocols.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * Leios-testnet (magic-164) nodes — and any newer leios-era cardano-node — propose N2N versionData
 * with a fifth trailing element. Bean's serve path rejected the WHOLE handshake with "versionData:
 * expected arity 2 or 4, got 5", so no modern node could ever connect, fetch our chain, or adopt
 * our forged blocks (observed fleet-wide on the relay fan-outs and the leios producer, 2026-07-14).
 * Postel: read the four known fields, skip trailing extension fields; a later trailing field must
 * never poison the entries that follow it in the proposal map.
 */
final class Regression_handshake_versiondata_arity5_rejected {

  /**
   * Propose map {15 => arity-4 data, 16 => arity-5 data}: both entries decode. HC83: the five-field
   * shape is v16's (perasSupport); it used to be written here under v14, which upstream's per-
   * version codec refuses (cardano-diffusion 1.3.0.1 {@code NodeToNode/Version.hs:217-223}) —
   * that case is now pinned as malformed below.
   */
  @Test
  void arity5VersionDataIsAcceptedAndTrailingFieldSkipped() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(0); // MsgProposeVersions
    w.writeMapHeader(2);
    w.writeUInt(15); // v15 with the plain 4-element shape
    w.writeArrayHeader(4).writeUInt(164).writeBool(false).writeUInt(0).writeBool(false);
    w.writeUInt(16); // v16 with its trailing 5th element (perasSupport)
    w.writeArrayHeader(5)
        .writeUInt(164)
        .writeBool(false)
        .writeUInt(1)
        .writeBool(false)
        .writeBool(true);

    var versions = Handshake.decodeOffers(new CborReader(MemorySegment.ofArray(w.toByteArray())));

    assertEquals(2, versions.size());
    assertEquals(164, versions.get(16).networkMagic());
    assertEquals(1, versions.get(16).peerSharing());
    assertFalse(versions.get(16).query());
    assertEquals(164, versions.get(15).networkMagic()); // positional integrity
    // NET4-1: peerSharing is a 0/1 flag, so the neighbour carries 0 (distinct from v16's 1).
    assertEquals(0, versions.get(15).peerSharing());
  }

  /**
   * HC83: arity is keyed on the version. A v14 offer with five fields, or with the pre-v11 two,
   * is malformed for that version (and only that version). A v16 offer with four fields is NOT
   * malformed: upstream ouroboros-network {@code 7732e7ec} sends four at v16, so v16 accepts both
   * four and five in every generation.
   */
  @Test
  void anArityThatDoesNotMatchItsVersionIsMalformed() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(0);
    w.writeMapHeader(3);
    w.writeUInt(14);
    w.writeArrayHeader(5)
        .writeUInt(164)
        .writeBool(false)
        .writeUInt(1)
        .writeBool(false)
        .writeBool(true);
    w.writeUInt(15);
    w.writeArrayHeader(2).writeUInt(164).writeBool(false);
    w.writeUInt(16);
    w.writeArrayHeader(4).writeUInt(164).writeBool(false).writeUInt(0).writeBool(false);
    var versions = Handshake.decodeOffers(new CborReader(MemorySegment.ofArray(w.toByteArray())));
    for (int v : new int[] {14, 15}) {
      assertTrue(versions.get(v).malformed(), "v" + v + " with the wrong arity is malformed");
      assertTrue(versions.get(v).decodeError().contains("arity"), versions.get(v).decodeError());
    }
    assertFalse(versions.get(16).malformed(), "v16 accepts four fields in every generation");
    assertEquals(164, versions.get(16).networkMagic());
  }

  /**
   * v16 accepts five fields in every generation too — including under the default ({@code
   * perasSupportFromVersion() == 17}), where the encoder never sends the fifth field itself.
   */
  @Test
  void v16Arity5DecodesUnderTheDefaultPerasThreshold() {
    assertEquals(17, Handshake.perasSupportFromVersion());
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(0);
    w.writeMapHeader(1);
    w.writeUInt(16);
    w.writeArrayHeader(5)
        .writeUInt(164)
        .writeBool(false)
        .writeUInt(1)
        .writeBool(false)
        .writeBool(true);
    var versions = Handshake.decodeOffers(new CborReader(MemorySegment.ofArray(w.toByteArray())));
    assertFalse(versions.get(16).malformed());
    assertEquals(164, versions.get(16).networkMagic());
    assertEquals(1, versions.get(16).peerSharing());
  }

  /** The client path hits the same decoder: an accept reply with v16's arity-5 data must parse. */
  @Test
  void acceptVersionWithArity5DataIsAccepted() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3).writeUInt(1).writeUInt(16); // MsgAcceptVersion v16
    w.writeArrayHeader(5)
        .writeUInt(164)
        .writeBool(false)
        .writeUInt(1)
        .writeBool(false)
        .writeBool(true);

    HandshakeResult result =
        Handshake.decodeResponse(new CborReader(MemorySegment.ofArray(w.toByteArray())));

    var accepted = assertInstanceOf(HandshakeResult.Accepted.class, result);
    assertEquals(16, accepted.version());
    assertEquals(164, accepted.data().networkMagic());
  }

  /**
   * Truly malformed shapes (arity 3, arity 1) are still refused, but per version, not for the whole
   * proposal (N-HS-RESIDUE, owner-approved retarget). Upstream decodes only the chosen version's
   * data ({@code acceptOrRefuse}) and replies {@code HandshakeDecodeError} for it; the decoder
   * therefore keeps the entry as {@link
   * com.zw3rk.bean.network.protocols.handshake.VersionData#malformed} and a well-formed
   * neighbour still decodes. The reply itself is pinned by {@code
   * Regression_n_hs_residue_decode_versions}.
   */
  @Test
  void arity3And1VersionDataStillRejected() {
    for (int arity : new int[] {1, 3}) {
      CborWriter w = new CborWriter();
      w.writeArrayHeader(2).writeUInt(0);
      w.writeMapHeader(2);
      w.writeUInt(14);
      w.writeArrayHeader(arity).writeUInt(164);
      if (arity == 3) {
        w.writeBool(false).writeUInt(1);
      }
      w.writeUInt(15); // a well-formed neighbour
      w.writeArrayHeader(4).writeUInt(164).writeBool(false).writeUInt(0).writeBool(false);
      var versions = Handshake.decodeOffers(new CborReader(MemorySegment.ofArray(w.toByteArray())));
      assertTrue(versions.get(14).malformed(), "arity " + arity + " is refused for its version");
      assertTrue(versions.get(14).decodeError().contains("arity"), versions.get(14).decodeError());
      assertFalse(versions.get(15).malformed());
      assertEquals(164, versions.get(15).networkMagic());
    }
  }
}
