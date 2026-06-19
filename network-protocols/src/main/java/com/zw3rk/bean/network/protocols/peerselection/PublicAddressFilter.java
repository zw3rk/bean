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
 */
public final class PublicAddressFilter {

  private PublicAddressFilter() {}

  /**
   * True iff {@code address} is a routable public address we may dial: rejects loopback (127/8,
   * ::1), any-local ({@code 0.0.0.0}, ::), link-local (169.254/16, fe80::/10), multicast (224/4,
   * ff00::/8), site-local (RFC1918 10/8, 172.16/12, 192.168/16, + deprecated fec0::/10), and IPv6
   * unique-local (fc00::/7).
   */
  public static boolean isPublic(InetAddress address) {
    if (address == null) {
      return false;
    }
    if (address.isLoopbackAddress()
        || address.isAnyLocalAddress()
        || address.isLinkLocalAddress()
        || address.isMulticastAddress()
        || address.isSiteLocalAddress()) {
      return false;
    }
    return !isUniqueLocalV6(address);
  }

  /**
   * True iff this discovered peer's address is routable/public (see {@link
   * #isPublic(InetAddress)}).
   */
  public static boolean isPublic(PeerAddress peer) {
    return peer != null && isPublic(addressOf(peer));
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
}
