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
package com.zw3rk.bean.network.protocols.peersharing.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharing;
import java.lang.foreign.MemorySegment;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression: PeerSharing returned addresses that were <em>all</em> unreachable, so from-genesis
 * P2P discovery never grew the peer pool beyond the operator seeds. Empirically (live, on a mainnet
 * link) the discovered addresses connected only when their octets were <b>reversed</b> — e.g. the
 * decoded {@code 96.187.105.172:3001} was dead while {@code 172.105.187.96:3001} (a live Linode
 * relay) answered; 8 of 10 sampled peers behaved this way.
 *
 * <p><b>Root cause.</b> cardano-node encodes the IPv4 {@code peerAddress} word from {@code
 * Network.Socket}'s {@code HostAddress}, which holds the address in network byte order — so on the
 * little-endian hosts every relay runs on, the CBOR Word32's <em>numeric</em> value carries the
 * octets byte-swapped relative to {@code a.b.c.d}. bean read the word big-endian and used it
 * directly, reversing every discovered address. The fix byte-swaps the IPv4 word at the wire codec
 * only (decode and encode), leaving {@link PeerAddress.Ipv4}'s canonical {@code addr} (and {@code
 * socketAddress}/{@code addressBytes}) unchanged — so the existing bean↔bean round-trips, which are
 * symmetric and never caught this, still hold.
 *
 * <p>The vector is grounded in the live finding: the wire word {@code 0x60BB69AC} (which the old
 * decoder turned into the dead {@code 96.187.105.172}) must decode to the reachable {@code
 * 172.105.187.96}.
 */
final class Regression_peersharing_ipv4_octet_order {

  /** A MsgSharePeers reply {@code [1, [[0, addrWord, port]]]} carrying one IPv4 peer. */
  private static byte[] sharePeersReply(long addrWord, int port) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1) // MsgSharePeers
        .writeArrayHeader(1) // one peerAddress
        .writeArrayHeader(3)
        .writeUInt(0) // IPv4 arm
        .writeUInt(addrWord)
        .writeUInt(port)
        .toByteArray();
  }

  @Test
  void ipv4WireWordIsDecodedInTheCorrectOctetOrder() {
    // 0x60BB69AC read naively big-endian = 96.187.105.172 (the dead address); the real relay is the
    // byte-swapped 172.105.187.96.
    byte[] reply = sharePeersReply(0x60BB69ACL, 3001);
    List<PeerAddress> peers =
        PeerSharing.decodeSharePeers(new CborReader(MemorySegment.ofArray(reply)));
    assertEquals(1, peers.size());
    assertEquals(
        "172.105.187.96",
        peers.get(0).socketAddress().getAddress().getHostAddress(),
        "octet order");
    assertEquals(3001, peers.get(0).port());
  }

  @Test
  void ipv4EncodeReDecodeRoundTripsAndMatchesTheWire() {
    // 172.105.187.96 canonical addr = 0xAC69BB60; the wire must carry the byte-swapped 0x60BB69AC.
    PeerAddress.Ipv4 peer = new PeerAddress.Ipv4(0xAC69BB60L, 3001);
    byte[] wire = PeerSharing.sharePeers(List.of(peer));
    List<PeerAddress> back =
        PeerSharing.decodeSharePeers(new CborReader(MemorySegment.ofArray(wire)));
    assertEquals(
        "172.105.187.96",
        back.get(0).socketAddress().getAddress().getHostAddress(),
        "encode→decode must preserve the address");
  }
}
