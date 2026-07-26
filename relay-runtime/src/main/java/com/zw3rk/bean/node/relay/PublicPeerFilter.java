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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * The PeerSharing PS-1 public-only address filter (#98) + the #156 DIAL-side dialability gate. A
 * relay may only gossip — and only spend a DIAL on — peers that are genuinely PUBLIC and dialable
 * from anywhere on the internet: never an address that is private, bound to the local host, scoped
 * to a private/overlay network, in the ISP-internal CGNAT shared range, or an ephemeral SOURCE
 * port. Sharing or dialing a non-public address pollutes the gossip graph and BURNS the fan-out cap
 * + connect threads on peers that always DIAL-FAIL (and could leak our internal fly-6PN swarm
 * topology), so this filter is a hard gate on both the PeerSharing responder's answer for a KNOWN
 * peer (advertise side, {@code RelayPeerRegistry}) and the peers the {@link RelayBootstrapDialer}
 * learns over PeerSharing and would otherwise dial (dial side, #156).
 *
 * <p><b>Excluded (non-dialable) address classes:</b>
 *
 * <ul>
 *   <li>the wildcard / unspecified address ({@code 0.0.0.0}, {@code ::})
 *   <li>loopback ({@code 127.0.0.0/8}, {@code ::1}) — a socat/SSH-forwarder or same-host peer
 *   <li>link-local ({@code 169.254.0.0/16}, {@code fe80::/10})
 *   <li>IPv4 site-local / RFC1918 private ({@code 10.0.0.0/8}, {@code 172.16.0.0/12}, {@code
 *       192.168.0.0/16})
 *   <li>IPv4 CGNAT / RFC 6598 shared address space ({@code 100.64.0.0/10}) — #156: an ISP-internal
 *       address a remote peer can never dial (the dominant undialable class magic-164 gossip
 *       returns; not covered by {@link InetAddress#isSiteLocalAddress()})
 *   <li>multicast ({@code 224.0.0.0/4}, {@code ff00::/8})
 *   <li>IPv6 unique-local ({@code fc00::/7}) — this covers the fly 6PN swarm ULA {@code fdaa::/16}
 *       (an internal swarm sibling must NEVER be shared with the public network)
 * </ul>
 *
 * Everything else — a routable public IPv4 or IPv6 — is dialable and shareable. The methods are
 * static + side-effect-free (no DNS: they inspect only the raw address bytes) so the registry and
 * any caller can align on the identical rule and unit-test it in isolation.
 */
public final class PublicPeerFilter {

  private PublicPeerFilter() {}

  /**
   * #156: the ephemeral / dynamic source-port floor. A port at or above this is an OS-assigned
   * ephemeral SOURCE port (Linux {@code ip_local_port_range} default {@code 32768–60999}; the IANA
   * dynamic range is {@code 49152–65535}), never a relay's stable LISTENING port — so an {@code
   * address:port} tuple learned from an inbound peer's source socket can never be dialed back to a
   * listener. Real Cardano relay listening ports are low + stable ({@code 3001}, {@code 6001}, …),
   * well below this floor. A query-friendly constant so the rule is documented + unit testable.
   */
  public static final int EPHEMERAL_PORT_FLOOR = 32768;

  /**
   * True iff {@code address} is a genuinely public, dialable address (see the class doc for the
   * excluded classes). {@code null} is never public.
   */
  public static boolean isPublicDialable(InetAddress address) {
    if (address == null) {
      return false;
    }
    if (address.isAnyLocalAddress() // 0.0.0.0 / ::
        || address.isLoopbackAddress() // 127.0.0.0/8, ::1
        || address.isLinkLocalAddress() // 169.254.0.0/16, fe80::/10
        || address.isSiteLocalAddress() // RFC1918 (IPv4 10/8, 172.16/12, 192.168/16)
        || address.isMulticastAddress() // 224.0.0.0/4, ff00::/8
        || isCgnatIpv4(address)) { // 100.64.0.0/10 (RFC 6598 CGNAT) — #156
      return false;
    }
    // IPv6 unique-local (fc00::/7) is NOT covered by isSiteLocalAddress (which only checks the
    // deprecated fec0::/10). This is the class that catches the fly 6PN swarm ULA fdaa::/16.
    return !isUniqueLocalIpv6(address);
  }

  /**
   * #156: true iff {@code port} is a plausible stable LISTENING port ({@code 1 ..
   * EPHEMERAL_PORT_FLOOR-1}) — i.e. NOT an OS-assigned ephemeral source port and not {@code 0}. See
   * {@link #EPHEMERAL_PORT_FLOOR}.
   */
  public static boolean isPlausibleListeningPort(int port) {
    return port > 0 && port < EPHEMERAL_PORT_FLOOR;
  }

  /**
   * #156: the DIAL-side admissibility gate — a peer learned over PeerSharing is worth a dial only
   * if its ADDRESS is genuinely public + dialable ({@link #isPublicDialable(PeerAddress)}) AND its
   * PORT is a plausible stable listening port ({@link #isPlausibleListeningPort(int)}). Applied by
   * {@link RelayBootstrapDialer} to its discovered set so the fan-out cap + connect threads are
   * never spent on undialable gossip (CGNAT / RFC1918 / loopback source addresses, ephemeral source
   * ports) that always DIAL-FAIL. {@code null} is never dialable.
   */
  public static boolean isDialablePeer(PeerAddress peer) {
    return peer != null && isPublicDialable(peer) && isPlausibleListeningPort(peer.port());
  }

  /**
   * True iff the {@link PeerAddress} resolves to a genuinely public, dialable address. Reconstructs
   * the {@link InetAddress} from the peer's raw address bytes (no DNS) and defers to {@link
   * #isPublicDialable(InetAddress)}. {@code null} is never public.
   */
  public static boolean isPublicDialable(PeerAddress peer) {
    if (peer == null) {
      return false;
    }
    try {
      // getByAddress builds the InetAddress purely from bytes — no name lookup, always synchronous.
      return isPublicDialable(InetAddress.getByAddress(peer.addressBytes()));
    } catch (UnknownHostException e) {
      // Only thrown for a wrong-length byte[]; PeerAddress.addressBytes() is always 4 or 16.
      return false;
    }
  }

  /**
   * True for an IPv6 unique-local address {@code fc00::/7} (first byte {@code 0xFC}/{@code 0xFD}).
   */
  private static boolean isUniqueLocalIpv6(InetAddress address) {
    if (!(address instanceof Inet6Address)) {
      return false;
    }
    byte[] b = address.getAddress();
    return b.length == 16 && (b[0] & 0xFE) == 0xFC;
  }

  /**
   * #156: true for an IPv4 address in the RFC 6598 CGNAT shared range {@code 100.64.0.0/10} —
   * exactly {@code 100.64.0.0 … 100.127.255.255}: first octet {@code 100}, second octet {@code
   * 64..127} (its top two bits are {@code 01}). Only IPv4; a 16-byte address is never CGNAT.
   */
  private static boolean isCgnatIpv4(InetAddress address) {
    byte[] b = address.getAddress();
    return b.length == 4 && (b[0] & 0xFF) == 100 && (b[1] & 0xC0) == 0x40;
  }
}
