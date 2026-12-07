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
package com.zw3rk.bean.network.protocols.peerselection;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Rejects non-routable addresses before we dial a <em>discovered</em> (untrusted) peer (PS-1, see
 * lode/audit-2026-06-19-network.md §6). A peer fed to us via PeerSharing, or sampled from an
 * on-chain pool relay, must not steer us at our own loopback, an RFC1918 / link-local internal host
 * (SSRF), a broadcast/multicast group, or {@code 0.0.0.0} — and a flood of such addresses must not
 * use us to reflect traffic at a third party (amplification / peer-set poisoning). cardano-node
 * applies the same filter to peer-shared and ledger-derived addresses.
 *
 * <p><b>Scope:</b> this guards <em>discovered</em> addresses only. Operator-configured root/local
 * peers are deliberately <em>not</em> filtered — a private devnet or an {@code ssh -R} reverse
 * tunnel (which terminates every inbound peer on {@code 127.0.0.1}) legitimately uses loopback /
 * private relays the operator chose, mirroring {@code RelayServer}'s loopback exemption.
 *
 * <p><b>#163 (producer-side symmetric with the relay-side #156):</b> the producer blends
 * PeerSharing-<em>discovered</em> relays into its (load-bearing) diffusion follow set, so the same
 * two undialable classes the relay dial-side caught must be rejected here too: the RFC 6598 CGNAT
 * shared range ({@code 100.64.0.0/10}, not caught by {@link InetAddress#isSiteLocalAddress}) and
 * ephemeral / implausible SOURCE ports (a PeerSharing tuple learned from an inbound peer's source
 * socket, never a stable listener). {@link #isDialablePeer(PeerAddress)} combines both — it is the
 * gate {@code PeerSharingDiscovery.admit} applies so undialable gossip never reaches the follow
 * set.
 */
public final class PublicAddressFilter {

  private PublicAddressFilter() {}

  /**
   * #163: the ephemeral / dynamic source-port floor. A port at or above this is an OS-assigned
   * ephemeral SOURCE port (Linux {@code ip_local_port_range} default {@code 32768–60999}; the IANA
   * dynamic range is {@code 49152–65535}), never a relay's stable LISTENING port — so an {@code
   * address:port} tuple learned from an inbound peer's source socket can never be dialed back to a
   * listener. Real Cardano relay listening ports are low + stable ({@code 3001}, {@code 6001}, …),
   * well below this floor. Kept identical to the relay-side {@code PublicPeerFilter} (#156).
   */
  public static final int EPHEMERAL_PORT_FLOOR = 32768;

  /**
   * True iff {@code address} is a routable public address we may dial: rejects loopback (127/8,
   * ::1), any-local ({@code 0.0.0.0}, ::), link-local (169.254/16, fe80::/10), multicast (224/4,
   * ff00::/8), site-local (RFC1918 10/8, 172.16/12, 192.168/16, + deprecated fec0::/10), IPv4 CGNAT
   * (RFC 6598 100.64.0.0/10, #163), IPv4 reserved/broadcast (240/4, AD117), and IPv6 unique-local
   * (fc00::/7).
   */
  public static boolean isPublic(InetAddress address) {
    if (address == null) {
      return false;
    }
    if (address.isLoopbackAddress()
        || address.isAnyLocalAddress()
        || address.isLinkLocalAddress()
        || address.isMulticastAddress()
        || address.isSiteLocalAddress()
        || isCgnatV4(address)) { // 100.64.0.0/10 (RFC 6598) — #163
      return false;
    }
    if (isReservedV4(address)) { // AD117: 240.0.0.0/4 incl. limited broadcast 255.255.255.255
      return false;
    }
    if (isUniqueLocalV6(address)) {
      return false;
    }
    return isPublicNat64(address);
  }

  /**
   * AD117: IPv4 240.0.0.0/4 (reserved, RFC 1112) which contains the limited broadcast address
   * 255.255.255.255; never a dialable peer.
   */
  private static boolean isReservedV4(InetAddress address) {
    byte[] b = address.getAddress();
    return b.length == 4 && (b[0] & 0xF0) == 0xF0;
  }

  /**
   * ZD50: NAT64. {@code 64:ff9b::/96} (RFC 6052) embeds an IPv4 address in its last four bytes, so
   * it is public only if that embedded address is; otherwise a peer-shared {@code 64:ff9b::a00:1}
   * would steer us at {@code 10.0.0.1} through a NAT64 gateway. {@code 64:ff9b:1::/48} (RFC 8215)
   * is local-use translation space and never a public peer. Any other address is unaffected.
   */
  private static boolean isPublicNat64(InetAddress address) {
    byte[] b = address.getAddress();
    if (b.length != 16 || b[0] != 0x00 || b[1] != 0x64 || (b[2] & 0xFF) != 0xFF
        || (b[3] & 0xFF) != 0x9B) {
      return true;
    }
    boolean wellKnown = true;
    for (int i = 4; i < 12; i++) {
      wellKnown &= b[i] == 0;
    }
    if (wellKnown) {
      try {
        return isPublic(InetAddress.getByAddress(java.util.Arrays.copyOfRange(b, 12, 16)));
      } catch (UnknownHostException impossibleLength) {
        return false;
      }
    }
    // 64:ff9b:1::/48: bytes 4..5 are 0x0001 and 6..7 are the rest of the /48.
    return !(b[4] == 0x00 && b[5] == 0x01);
  }

  /**
   * True iff this discovered peer's address is routable/public (see {@link
   * #isPublic(InetAddress)}).
   */
  public static boolean isPublic(PeerAddress peer) {
    return peer != null && isPublic(addressOf(peer));
  }

  /**
   * #163: true iff {@code port} is a plausible stable LISTENING port ({@code 1 ..
   * EPHEMERAL_PORT_FLOOR-1}) — i.e. NOT an OS-assigned ephemeral source port and not {@code 0}. See
   * {@link #EPHEMERAL_PORT_FLOOR}.
   */
  public static boolean isPlausibleListeningPort(int port) {
    return port > 0 && port < EPHEMERAL_PORT_FLOOR;
  }

  /**
   * #163: the DIAL-side admissibility gate for a <em>discovered</em> peer — worth dialing only if
   * its ADDRESS is genuinely public ({@link #isPublic(PeerAddress)}) AND its PORT is a plausible
   * stable listening port ({@link #isPlausibleListeningPort(int)}). Applied by {@code
   * PeerSharingDiscovery.admit} so the producer's follow set is never grown by CGNAT / RFC1918 /
   * loopback source addresses or ephemeral source ports that always fail the dial. {@code null} is
   * never dialable.
   */
  public static boolean isDialablePeer(PeerAddress peer) {
    return peer != null && isPublic(peer) && isPlausibleListeningPort(peer.port());
  }

  private static InetAddress addressOf(PeerAddress peer) {
    try {
      // Raw bytes (4 or 16, validated by PeerAddress) — no DNS lookup.
      return InetAddress.getByAddress(peer.addressBytes());
    } catch (UnknownHostException impossibleLength) {
      return null; // a non-4/16-byte address is malformed → treat as non-public (reject)
    }
  }

  /**
   * IPv6 unique-local fc00::/7 — {@link InetAddress#isSiteLocalAddress} only covers the old
   * fec0::/10.
   */
  private static boolean isUniqueLocalV6(InetAddress address) {
    byte[] b = address.getAddress();
    return b.length == 16 && (b[0] & 0xFE) == 0xFC;
  }

  /**
   * #163: IPv4 CGNAT / RFC 6598 shared address space {@code 100.64.0.0/10} — exactly {@code
   * 100.64.0.0 … 100.127.255.255}: first octet {@code 100}, second octet {@code 64..127} (its top
   * two bits are {@code 01}). Only IPv4; a 16-byte address is never CGNAT. Not covered by {@link
   * InetAddress#isSiteLocalAddress}.
   */
  private static boolean isCgnatV4(InetAddress address) {
    byte[] b = address.getAddress();
    return b.length == 4 && (b[0] & 0xFF) == 100 && (b[1] & 0xC0) == 0x40;
  }
}
