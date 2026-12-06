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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.ArrayList;
import java.util.List;

/**
 * Codec for the PeerSharing mini-protocol (id 10) — peer-address gossip for the P2P peer-selection
 * governor. Verified against ouroboros-network@1671947b ({@code PeerSharing/Codec.hs} + {@code
 * PeerSelection/PeerSharing/Codec.hs}):
 *
 * <pre>
 *   msgShareRequest = [0, word8]               ; request up to `amount` peer addresses
 *   msgSharePeers   = [1, [* peerAddress]]      ; reply (possibly fewer, possibly empty)
 *   msgDone         = [2]
 *   peerAddress     = [0, word32, word16]                         ; ipv4 + port
 *                   / [1, word32, word32, word32, word32, word16]  ; ipv6 + port
 * </pre>
 *
 * State machine: the client (initiator) has agency in {@code StIdle} (sends a request or done); the
 * server (responder) has agency in {@code StBusy} (sends the peers). See {@code
 * lode/research/ouroboros-network/peer-sharing.md}.
 *
 * <p><b>List encoding asymmetry.</b> The reference encodes a non-empty peer list as an
 * <em>indefinite</em> CBOR array (empty as a definite {@code []}); its decoder accepts either. So
 * bean's decoder handles both (real peers send indefinite — {@link CborReader#tryReadBreak()}),
 * while bean's encoder emits a definite array of any length — equally CDDL-valid and decodable.
 */
public final class PeerSharing {

  private PeerSharing() {}

  // ---- client (initiator) outbound: StIdle ----------------------------------------------

  /**
   * Encode MsgShareRequest (tag 0) asking for up to {@code amount} peer addresses.
   *
   * @throws IllegalArgumentException if {@code amount} is outside the word8 range [0, 255].
   */
  public static byte[] shareRequest(int amount) {
    if (amount < 0 || amount > 0xFF) {
      throw new IllegalArgumentException(
          "PeerSharing amount out of word8 range [0, 255]: " + amount);
    }
    return new CborWriter().writeArrayHeader(2).writeUInt(0).writeUInt(amount).toByteArray();
  }

  /** Encode MsgDone (tag 2) — the client ends the protocol. */
  public static byte[] done() {
    return new CborWriter().writeArrayHeader(1).writeUInt(2).toByteArray();
  }

  // ---- server (responder) outbound: StBusy -----------------------------------------------

  /** Encode MsgSharePeers (tag 1) replying with {@code peers} (indefinite when non-empty, as the reference). */
  public static byte[] sharePeers(List<PeerAddress> peers) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(1);
    // CN118: the reference's encodeListWith is indefinite (9f .. ff) when non-empty, 0x80 empty.
    if (peers.isEmpty()) {
      w.writeArrayHeader(0);
    } else {
      w.beginIndefiniteArray();
      for (PeerAddress p : peers) {
        encodePeerAddress(w, p);
      }
      w.writeBreak();
    }
    return w.toByteArray();
  }

  /** Encode a single peer address (the {@code peerAddress} CDDL production) into {@code w}. */
  static void encodePeerAddress(CborWriter w, PeerAddress address) {
    switch (address) {
      case PeerAddress.Ipv4 v4 ->
          w.writeArrayHeader(3).writeUInt(0).writeUInt(ipv4Swap(v4.addr())).writeUInt(v4.port());
      case PeerAddress.Ipv6 v6 ->
          w.writeArrayHeader(6)
              .writeUInt(1)
              .writeUInt(v6.w1())
              .writeUInt(v6.w2())
              .writeUInt(v6.w3())
              .writeUInt(v6.w4())
              .writeUInt(v6.port());
    }
  }

  // ---- decoding --------------------------------------------------------------------------

  /** Decode MsgSharePeers ({@code [1, [* peerAddress]]}) — the client's inbound reply. */
  public static List<PeerAddress> decodeSharePeers(CborReader r) {
    long arity = r.readArrayHeader();
    long tag = r.readUInt();
    if (tag != 1) {
      throw new ProtocolException("expected MsgSharePeers (tag 1) but got tag " + tag);
    }
    if (arity != 2) {
      throw new ProtocolException("MsgSharePeers expected arity 2, got " + arity);
    }
    return decodePeerList(r);
  }

  /** Decode a {@code peerAddresses = [* peerAddress]} list — definite or indefinite. */
  private static List<PeerAddress> decodePeerList(CborReader r) {
    long n = r.readArrayHeader();
    List<PeerAddress> peers = new ArrayList<>();
    if (n < 0) { // indefinite array: read until the break marker
      while (!r.tryReadBreak()) {
        peers.add(decodePeerAddress(r));
      }
    } else {
      for (long i = 0; i < n; i++) {
        peers.add(decodePeerAddress(r));
      }
    }
    return List.copyOf(peers);
  }

  /** Decode a single {@code peerAddress} (IPv4 arm {@code [0,…]} or IPv6 arm {@code [1,…]}). */
  public static PeerAddress decodePeerAddress(CborReader r) {
    long arity = r.readArrayHeader();
    long disc = r.readUInt();
    // Compare the whole discriminator: an (int) narrowing would read 2^32 as IPv4.
    if (disc == 0) {
      if (arity != 3) {
        throw new ProtocolException("IPv4 peerAddress expected arity 3, got " + arity);
      }
      long addr = ipv4Swap(readWord32(r, "ipv4 addr"));
      int port = readPort(r);
      return new PeerAddress.Ipv4(addr, port);
    }
    if (disc == 1) {
      if (arity != 6) {
        throw new ProtocolException("IPv6 peerAddress expected arity 6, got " + arity);
      }
      long w1 = readWord32(r, "ipv6 w1");
      long w2 = readWord32(r, "ipv6 w2");
      long w3 = readWord32(r, "ipv6 w3");
      long w4 = readWord32(r, "ipv6 w4");
      int port = readPort(r);
      return new PeerAddress.Ipv6(w1, w2, w3, w4, port);
    }
    throw new ProtocolException(
        "unexpected peerAddress discriminator " + Long.toUnsignedString(disc));
  }

  /** A request the responder handles in {@code StIdle}: share more peers, or done. */
  public sealed interface Request permits Request.ShareRequest, Request.Done {
    record ShareRequest(int amount) implements Request {}

    record Done() implements Request {}
  }

  /**
   * Decode the responder's inbound: MsgShareRequest ({@code [0, amount]}) or MsgDone ({@code [2]}).
   */
  public static Request decodeRequest(CborReader r) {
    long arity = r.readArrayHeader();
    long tag = r.readUInt();
    // Compare the whole tag: an (int) narrowing would read 2^32 as MsgShareRequest.
    if (tag == 0) {
      if (arity != 2) {
        throw new ProtocolException("MsgShareRequest expected arity 2, got " + arity);
      }
      long amount = r.readUInt();
      if (amount < 0 || amount > 0xFF) {
        throw new ProtocolException(
            "MsgShareRequest amount out of word8 range: " + Long.toUnsignedString(amount));
      }
      return new Request.ShareRequest((int) amount);
    }
    if (tag == 2) {
      if (arity != 1) {
        throw new ProtocolException("MsgDone expected arity 1, got " + arity);
      }
      return new Request.Done();
    }
    throw new ProtocolException(
        "unexpected PeerSharing request tag " + Long.toUnsignedString(tag));
  }

  // ---- decode helpers: reject non-conformant wire values as protocol errors ---------------

  /**
   * Byte-swap an IPv4 {@code peerAddress} word between bean's canonical big-endian {@code addr}
   * (0x7F000001 == 127.0.0.1) and the wire. cardano-node encodes the word from {@code
   * Network.Socket}'s {@code HostAddress}, which holds the address in network byte order — so on
   * the little-endian hosts relays run on, the CBOR Word32's numeric value carries the octets
   * reversed. Symmetric, so it applies to both decode and encode ({@code
   * Regression_peersharing_ipv4_octet_order}). IPv6 is unaffected: {@code HostAddress6} is read as
   * four network-order words, not a byte-swapped scalar.
   */
  private static long ipv4Swap(long word) {
    return Integer.reverseBytes((int) word) & 0xFFFF_FFFFL;
  }

  private static long readWord32(CborReader r, String field) {
    long v = r.readUInt();
    if (v < 0 || v > PeerAddress.MAX_WORD32) {
      throw new ProtocolException(field + " out of word32 range: " + v);
    }
    return v;
  }

  private static int readPort(CborReader r) {
    long v = r.readUInt();
    if (v < 0 || v > PeerAddress.MAX_WORD16) {
      throw new ProtocolException("port out of word16 range: " + v);
    }
    return (int) v;
  }
}
