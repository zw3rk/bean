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

/**
 * A remote peer's socket address as exchanged by the PeerSharing mini-protocol (id 10) — an IPv4 or
 * IPv6 address plus a TCP port. Mirrors {@code encodeRemoteAddress}/{@code decodeRemoteAddress}
 * (ouroboros-network@1671947b, {@code PeerSelection/PeerSharing/Codec.hs}): the v14 wire carries
 * the raw address words and the port only — the IPv6 {@code flowInfo}/{@code scopeId} are not on
 * the wire (obsolete v11-13 carried them). Unix-socket addresses are never shared.
 *
 * <p>Address words are 32-bit unsigned, held in a {@code long} ({@code 0 .. 2^32-1}); the port is a
 * 16-bit unsigned, held in an {@code int} ({@code 0 .. 65535}). Compact constructors validate the
 * ranges so an out-of-range value can never reach the encoder.
 */
public sealed interface PeerAddress permits PeerAddress.Ipv4, PeerAddress.Ipv6 {

  long MAX_WORD32 = 0xFFFF_FFFFL;
  int MAX_WORD16 = 0xFFFF;

  /** The TCP port (0..65535). */
  int port();

  /** The raw address bytes (4 for IPv4, 16 for IPv6), big-endian. */
  byte[] addressBytes();

  /** This peer as a connectable {@link java.net.InetSocketAddress}. */
  default java.net.InetSocketAddress socketAddress() {
    try {
      return new java.net.InetSocketAddress(
          java.net.InetAddress.getByAddress(addressBytes()), port());
    } catch (java.net.UnknownHostException e) {
      // getByAddress only rejects a wrong-length array; addressBytes() is always 4 or 16.
      throw new IllegalStateException("fixed-length raw address cannot be an unknown host", e);
    }
  }

  /**
   * Build a {@link PeerAddress} from a resolved {@link java.net.InetAddress} + port — the reverse
   * of {@link #socketAddress()}, used by DNS resolution to turn a relay's resolved addresses into
   * connectable peers.
   */
  static PeerAddress of(java.net.InetAddress address, int port) {
    byte[] b = address.getAddress();
    return switch (b.length) {
      case 4 -> new Ipv4(word32(b, 0), port);
      case 16 -> new Ipv6(word32(b, 0), word32(b, 4), word32(b, 8), word32(b, 12), port);
      default -> throw new IllegalArgumentException("unexpected address length: " + b.length);
    };
  }

  /** Read a big-endian unsigned 32-bit word from {@code b[off..off+3]}. */
  private static long word32(byte[] b, int off) {
    return ((b[off] & 0xFFL) << 24)
        | ((b[off + 1] & 0xFFL) << 16)
        | ((b[off + 2] & 0xFFL) << 8)
        | (b[off + 3] & 0xFFL);
  }

  /** An IPv4 peer: a single 32-bit address word and a port. */
  record Ipv4(long addr, int port) implements PeerAddress {
    public Ipv4 {
      requireWord32(addr, "addr");
      requireWord16(port, "port");
    }

    @Override
    public byte[] addressBytes() {
      return new byte[] {
        (byte) (addr >>> 24), (byte) (addr >>> 16), (byte) (addr >>> 8), (byte) addr
      };
    }
  }

  /** An IPv6 peer: four 32-bit address words (high to low) and a port. */
  record Ipv6(long w1, long w2, long w3, long w4, int port) implements PeerAddress {
    public Ipv6 {
      requireWord32(w1, "w1");
      requireWord32(w2, "w2");
      requireWord32(w3, "w3");
      requireWord32(w4, "w4");
      requireWord16(port, "port");
    }

    @Override
    public byte[] addressBytes() {
      byte[] b = new byte[16];
      long[] words = {w1, w2, w3, w4};
      for (int i = 0; i < 4; i++) {
        b[i * 4] = (byte) (words[i] >>> 24);
        b[i * 4 + 1] = (byte) (words[i] >>> 16);
        b[i * 4 + 2] = (byte) (words[i] >>> 8);
        b[i * 4 + 3] = (byte) words[i];
      }
      return b;
    }
  }

  private static void requireWord32(long v, String field) {
    if (v < 0 || v > MAX_WORD32) {
      throw new IllegalArgumentException(field + " out of word32 range [0, 2^32-1]: " + v);
    }
  }

  private static void requireWord16(int v, String field) {
    if (v < 0 || v > MAX_WORD16) {
      throw new IllegalArgumentException(field + " out of word16 range [0, 65535]: " + v);
    }
  }
}
