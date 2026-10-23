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
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * NET4-1: {@link Handshake#decodeResponse}, {@code decodeVersionData} and {@code
 * decodeRefuseReason} must validate 64-bit CBOR uints before narrowing to {@code int}. Without the
 * fix any uint whose low 32 bits match a known tag, version, {@code peerSharing} flag or refuse
 * code is silently truncated modulo 2<sup>32</sup> and accepted as a conformant handshake payload.
 */
final class Regression_net4_1_handshake_narrowing {

  private static HandshakeResult decode(byte[] bytes) {
    return Handshake.decodeResponse(new CborReader(MemorySegment.ofArray(bytes)));
  }

  /** {@code MsgAcceptVersion} with valid version data, but the tag carries high bits. */
  private static byte[] acceptFrame(long tag, long version, long peerSharing) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3).writeUInt(tag).writeUInt(version);
    w.writeArrayHeader(4).writeUInt(2).writeBool(true).writeUInt(peerSharing).writeBool(false);
    return w.toByteArray();
  }

  /** {@code MsgRefuse} wrapping a reason array built by {@code reason}. */
  private static byte[] refuseFrame(CborWriter reason) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(2);
    w.writeEncoded(reason.toByteArray());
    return w.toByteArray();
  }

  @Test
  void rejectsTagWithHighBitsSet() {
    // Low 32 bits name MsgAcceptVersion (1), but the uint is 2^32 + 1.
    assertThrows(HandshakeException.class, () -> decode(acceptFrame(0x1_0000_0001L, 14, 0)));
  }

  @Test
  void rejectsVersionWithHighBitsSet() {
    // Low 32 bits name version 14, but the uint is 2^32 + 14.
    assertThrows(HandshakeException.class, () -> decode(acceptFrame(1, 0x1_0000_000EL, 0)));
  }

  @Test
  void rejectsPeerSharingWithHighBitsSet() {
    // Low 32 bits read as peerSharing=1, but the uint is 2^32 + 1.
    assertThrows(HandshakeException.class, () -> decode(acceptFrame(1, 14, 0x1_0000_0001L)));
  }

  @Test
  void rejectsPeerSharingAboveOne() {
    // A small but out-of-range peerSharing flag is not a boolean 0/1 either.
    assertThrows(HandshakeException.class, () -> decode(acceptFrame(1, 14, 2)));
  }

  @Test
  void rejectsRefuseCodeWithHighBitsSet() {
    // Low 32 bits name VersionMismatch (0), but the uint is 2^32.
    CborWriter reason = new CborWriter();
    reason.writeArrayHeader(2).writeUInt(0x1_0000_0000L).writeArrayHeader(0);
    assertThrows(HandshakeException.class, () -> decode(refuseFrame(reason)));
  }

  @Test
  void rejectsRefuseVersionWithHighBitsSet() {
    // HandshakeDecodeError naming version 2^32 + 14.
    CborWriter reason = new CborWriter();
    reason.writeArrayHeader(3).writeUInt(1).writeUInt(0x1_0000_000EL).writeText("bad");
    assertThrows(HandshakeException.class, () -> decode(refuseFrame(reason)));
  }

  @Test
  void rejectsRefusedVersionWithHighBitsSet() {
    // Refused naming version 2^32 + 14.
    CborWriter reason = new CborWriter();
    reason.writeArrayHeader(3).writeUInt(2).writeUInt(0x1_0000_000EL).writeText("no");
    assertThrows(HandshakeException.class, () -> decode(refuseFrame(reason)));
  }

  @Test
  void rejectsVersionListEntryWithHighBitsSet() {
    // VersionMismatch listing one version whose uint is 2^32 + 11.
    CborWriter reason = new CborWriter();
    reason.writeArrayHeader(2).writeUInt(0).writeArrayHeader(1).writeUInt(0x1_0000_000BL);
    assertThrows(HandshakeException.class, () -> decode(refuseFrame(reason)));
  }

  @Test
  void acceptsConformantAcceptAsPositiveControl() {
    // [1, 14, [2, true, 0, false]] — the same shape with in-range values still decodes.
    HandshakeResult result = decode(acceptFrame(1, 14, 0));
    HandshakeResult.Accepted accepted = assertInstanceOf(HandshakeResult.Accepted.class, result);
    assertEquals(14, accepted.version());
    assertEquals(0, accepted.data().peerSharing());
  }

  @Test
  void acceptsConformantRefuseAsPositiveControl() {
    // [2, [0, [11, 12]]] — an in-range VersionMismatch still decodes to a Refused.
    CborWriter reason = new CborWriter();
    reason.writeArrayHeader(2).writeUInt(0).writeArrayHeader(2).writeUInt(11).writeUInt(12);
    HandshakeResult result = decode(refuseFrame(reason));
    HandshakeResult.Refused refused = assertInstanceOf(HandshakeResult.Refused.class, result);
    assertTrue(refused.reason().contains("VersionMismatch"), refused.reason());
  }
}
