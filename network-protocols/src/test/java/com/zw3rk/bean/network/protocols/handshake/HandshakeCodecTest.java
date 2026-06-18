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
package com.zw3rk.bean.network.protocols.handshake;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/** Encoding of MsgProposeVersions and decoding of accept/refuse replies. */
final class HandshakeCodecTest {

  private static byte[] hex(String s) {
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static HandshakeResult decode(String hex) {
    return Handshake.decodeResponse(new CborReader(MemorySegment.ofArray(hex(hex))));
  }

  // ── propose ───────────────────────────────────────────────────────────────

  @Test
  void proposeVersionsHasAscendingKeysAndCorrectArity() {
    byte[] enc = Handshake.proposeVersions(2, 7, 14);
    CborReader r = new CborReader(MemorySegment.ofArray(enc));
    assertEquals(2, r.readArrayHeader());
    assertEquals(0, r.readUInt()); // MsgProposeVersions tag
    assertEquals(8, r.readMapHeader()); // versions 7..14

    int expectedVersion = 7;
    for (int i = 0; i < 8; i++) {
      assertEquals(expectedVersion, r.readUInt());
      long arity = r.readArrayHeader();
      // v<=10 carry [magic, initiatorOnly]; v>=11 add [peerSharing, query].
      assertEquals(expectedVersion >= 11 ? 4 : 2, arity);
      assertEquals(2, r.readUInt()); // network magic
      assertTrue(r.readBool()); // initiatorOnly = true (client)
      if (arity == 4) {
        assertEquals(0, r.readUInt()); // peerSharing
        r.readBool(); // query
      }
      expectedVersion++;
    }
  }

  @Test
  void proposeVersionsCarriesDiffusionModeFlag() {
    // DIFF-1: an outbound connection that ALSO serves its chain must advertise
    // InitiatorAndResponder (initiatorOnly=false) so the peer may ChainSync our forged blocks
    // back. Assert the flag round-trips on the wire for every offered version, and contrast with
    // the default (pure initiator) proposal.
    var responder = Handshake.decodeProposal(reader(Handshake.proposeVersions(2, 7, 14, false)));
    var initiator = Handshake.decodeProposal(reader(Handshake.proposeVersions(2, 7, 14, true)));
    for (int v = 7; v <= 14; v++) {
      assertEquals(false, responder.get(v).initiatorOnly(), "v" + v + " advertises responder");
      assertTrue(initiator.get(v).initiatorOnly(), "v" + v + " stays initiator-only by default");
    }
    // The no-flag overload keeps the historical initiator-only default.
    assertTrue(
        Handshake.decodeProposal(reader(Handshake.proposeVersions(2, 7, 14)))
            .get(14)
            .initiatorOnly());
  }

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  // ── accept ──────────────────────────────────────────────────────────────��─

  @Test
  void decodesAcceptWithExtendedVersionData() {
    // [1, 14, [2, true, 0, false]]
    HandshakeResult result = decode("83010e8402f500f4");
    HandshakeResult.Accepted accepted = assertInstanceOf(HandshakeResult.Accepted.class, result);
    assertEquals(14, accepted.version());
    assertEquals(2L, accepted.data().networkMagic());
    assertTrue(accepted.data().initiatorOnly());
    assertEquals(0, accepted.data().peerSharing());
  }

  @Test
  void decodesAcceptWithLegacyVersionData() {
    // [1, 7, [2, true]]
    HandshakeResult result = decode("8301078202f5");
    HandshakeResult.Accepted accepted = assertInstanceOf(HandshakeResult.Accepted.class, result);
    assertEquals(7, accepted.version());
    assertEquals(2L, accepted.data().networkMagic());
  }

  // ── refuse ──────────────────────────────────────────────────────────────��─

  @Test
  void decodesRefuseVersionMismatch() {
    // [2, [0, [11, 12, 13, 14]]]
    HandshakeResult result = decode("82028200840b0c0d0e");
    HandshakeResult.Refused refused = assertInstanceOf(HandshakeResult.Refused.class, result);
    assertTrue(refused.reason().contains("VersionMismatch"), refused.reason());
    assertTrue(refused.reason().contains("[11,12,13,14]"), refused.reason());
  }

  // ── negative ────────────────────────────────────────────────────────────��─

  @Test
  void rejectsUnknownMessageTag() {
    // [9] — not accept/refuse/queryReply
    assertThrows(HandshakeException.class, () -> decode("8109"));
  }
}
