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
package com.zw3rk.bean.network.protocols.peersharing;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Codec tests for the PeerSharing mini-protocol (id 10), verified against
 * ouroboros-network@1671947b (PeerSharing/Codec.hs + PeerSelection/PeerSharing/Codec.hs):
 *
 * <pre>
 *   msgShareRequest = [0, word8]
 *   msgSharePeers   = [1, [* peerAddress]]
 *   msgDone         = [2]
 *   peerAddress     = [0, word32, word16]                     ; ipv4 + port
 *                   / [1, word32, word32, word32, word32, word16] ; ipv6 + port
 * </pre>
 */
final class PeerSharingCodecTest {

  private static byte[] hex(String s) {
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static CborReader reader(String hex) {
    return new CborReader(MemorySegment.ofArray(hex(hex)));
  }

  // ---- positive: client outbound framing ------------------------------------------------

  @Test
  void encodesShareRequestAndDone() {
    assertArrayEquals(hex("820005"), PeerSharing.shareRequest(5)); // [0, 5]
    assertArrayEquals(hex("820018ff"), PeerSharing.shareRequest(255)); // [0, 255]
    assertArrayEquals(hex("8102"), PeerSharing.done()); // [2]
  }

  @Test
  void encodesEmptyAndNonEmptySharePeers() {
    assertArrayEquals(hex("820180"), PeerSharing.sharePeers(List.of())); // [1, []]
    // [1, [ [0, addrWord, 3001] ]] — IPv4 127.0.0.1:3001, indefinite array (CN118; was the definite 8201 81...). The wire word is the
    // byte-swapped 0100007f (cardano's network-order HostAddress), not the canonical 7f000001 —
    // see Regression_peersharing_ipv4_octet_order.
    assertArrayEquals(
        hex("82019f83001a0100007f190bb9ff"),
        PeerSharing.sharePeers(List.of(new PeerAddress.Ipv4(0x7F000001L, 3001))));
  }

  // ---- positive: peer-address + list round-trips ----------------------------------------

  @Test
  void roundTripsPeerAddresses() {
    PeerAddress v4 = new PeerAddress.Ipv4(0x01020304L, 1234);
    PeerAddress v6 = new PeerAddress.Ipv6(1L, 2L, 3L, 4L, 5);
    byte[] encoded = PeerSharing.sharePeers(List.of(v4, v6));
    assertEquals(
        List.of(v4, v6),
        PeerSharing.decodeSharePeers(new CborReader(MemorySegment.ofArray(encoded))));
  }

  @Test
  void decodesIndefiniteSharePeers() {
    // What a real node sends: [1, <indef> peer1 peer2 break]. peer1 = IPv4 wire word 01020304,
    // which is the byte-swapped form of IP 4.3.2.1:1234 (see
    // Regression_peersharing_ipv4_octet_order);
    // peer2 = IPv6 (1,2,3,4):5. 9f starts the indefinite array, ff is the break.
    List<PeerAddress> peers =
        PeerSharing.decodeSharePeers(
            reader("82019f83001a01020304" + "1904d2" + "86010102030405" + "ff"));
    assertEquals(
        List.of(new PeerAddress.Ipv4(0x04030201L, 1234), new PeerAddress.Ipv6(1L, 2L, 3L, 4L, 5)),
        peers);
  }

  @Test
  void decodesEmptyDefiniteSharePeers() {
    assertEquals(List.of(), PeerSharing.decodeSharePeers(reader("820180"))); // [1, []]
  }

  // ---- positive: responder inbound (request) --------------------------------------------

  @Test
  void decodesRequest() {
    assertEquals(
        new PeerSharing.Request.ShareRequest(7), PeerSharing.decodeRequest(reader("820007")));
    assertEquals(new PeerSharing.Request.Done(), PeerSharing.decodeRequest(reader("8102")));
  }

  // ---- negative: range validation -------------------------------------------------------

  @Test
  void rejectsOutOfRangeAmount() {
    assertThrows(IllegalArgumentException.class, () -> PeerSharing.shareRequest(256));
    assertThrows(IllegalArgumentException.class, () -> PeerSharing.shareRequest(-1));
  }

  @Test
  void rejectsOutOfRangePeerAddressFields() {
    assertThrows(
        IllegalArgumentException.class, () -> new PeerAddress.Ipv4(0x7F000001L, 70_000)); // port
    assertThrows(
        IllegalArgumentException.class, () -> new PeerAddress.Ipv4(0x1_0000_0000L, 80)); // word32
    assertThrows(IllegalArgumentException.class, () -> new PeerAddress.Ipv4(-1L, 80)); // word32
    assertThrows(
        IllegalArgumentException.class, () -> new PeerAddress.Ipv6(1L, 2L, 3L, 0x1_0000_0000L, 5));
  }

  // ---- negative: malformed / adversarial wire -------------------------------------------

  @Test
  void rejectsUnexpectedRequestTag() {
    // [1, []] is a server message; in StIdle the responder must reject it.
    assertThrows(ProtocolException.class, () -> PeerSharing.decodeRequest(reader("820180")));
  }

  @Test
  void rejectsSharePeersWithWrongOuterTag() {
    // [0, []] — tag 0 is MsgShareRequest, not MsgSharePeers.
    assertThrows(ProtocolException.class, () -> PeerSharing.decodeSharePeers(reader("820080")));
  }

  @Test
  void rejectsPeerAddressWithBadDiscriminator() {
    // [2, 5] — neither IPv4 (0) nor IPv6 (1).
    assertThrows(ProtocolException.class, () -> PeerSharing.decodePeerAddress(reader("820205")));
  }

  @Test
  void rejectsPeerAddressWithWrongArity() {
    // [0, 0x01020304] — IPv4 missing its port (arity 2, expected 3).
    assertThrows(
        ProtocolException.class, () -> PeerSharing.decodePeerAddress(reader("82001a01020304")));
  }
}
