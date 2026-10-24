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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * N2C34-2: {@link NodeToClientHandshake#decodeResponse} must validate 64-bit CBOR uints before
 * narrowing them. Without the fix any uint whose low 16 bits name a flagged N2C version, or whose
 * low 32 bits name a known tag, is silently truncated and accepted as a conformant handshake
 * response — so an unflagged N2N version or a high-bits alias decodes as a valid N2C {@code
 * Accepted}.
 */
final class Regression_n2c34_2_response_narrowing {

  /** {@code MsgAcceptVersion} with caller-chosen wire tag and version uints. */
  private static byte[] acceptFrame(long tag, long version, long magic) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3).writeUInt(tag).writeUInt(version);
    w.writeArrayHeader(2).writeUInt(magic).writeBool(false);
    return w.toByteArray();
  }

  private static NodeToClientHandshake.Result decode(byte[] bytes) {
    return NodeToClientHandshake.decodeResponse(new CborReader(MemorySegment.ofArray(bytes)));
  }

  @Test
  void rejectsUnflaggedN2nVersion() {
    // A bare N2N version number (bit 15 clear) is not an N2C version.
    assertThrows(CborException.class, () -> decode(acceptFrame(1, 16, 2)));
  }

  @Test
  void rejectsVersionWithHighBitsSet() {
    // Low 16 bits name flagged V16, but bit 32 is set.
    assertThrows(CborException.class, () -> decode(acceptFrame(1, 0x1_0000_8010L, 2)));
  }

  @Test
  void rejectsTagWithHighBitsSet() {
    // Low 32 bits name MsgAcceptVersion (1), but the uint is 2^32 + 1.
    assertThrows(CborException.class, () -> decode(acceptFrame(0x1_0000_0001L, 0x8010, 2)));
  }

  @Test
  void rejectsQueryReplyTag() {
    // Tag 3 is MsgQueryReply, not a session response.
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(3);
    w.writeMapHeader(1).writeUInt(0x8010);
    w.writeArrayHeader(2).writeUInt(2).writeBool(false);
    assertThrows(CborException.class, () -> decode(w.toByteArray()));
  }

  @Test
  void acceptsFlaggedVersionAsPositiveControl() {
    // [1, 0x8010, [2, false]] — the same shape with in-range values still decodes.
    NodeToClientHandshake.Result result = decode(acceptFrame(1, 0x8010, 2));
    assertTrue(result.accepted());
    assertEquals(16, result.version());
    assertEquals(2, result.networkMagic());
  }

  @Test
  void acceptsRefuseAsPositiveControl() {
    // [2, 0] — MsgRefuse still decodes to a refusal.
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(2).writeUInt(0);
    NodeToClientHandshake.Result result = decode(w.toByteArray());
    assertFalse(result.accepted());
  }
}
