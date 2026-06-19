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
package com.zw3rk.bean.sentry.protocol;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

/**
 * Converts the N2N PeerSharing wire address (an IPv4/IPv6 record) into the sentry's host:port {@link
 * PeerAddress}, rendering the IP in canonical text form. (Both {@code PeerAddress} types share a
 * simple name; the peer-sharing one is fully qualified here to avoid the same-package clash.)
 */
public final class PeerAddresses {

  private PeerAddresses() {}

  /** Convert one shared address; throws only on an impossible malformed address length. */
  public static PeerAddress fromShared(
      com.zw3rk.bean.network.protocols.peersharing.PeerAddress shared) {
    return switch (shared) {
      case com.zw3rk.bean.network.protocols.peersharing.PeerAddress.Ipv4 v4 ->
          new PeerAddress(ip(v4.addressBytes()), v4.port());
      case com.zw3rk.bean.network.protocols.peersharing.PeerAddress.Ipv6 v6 ->
          new PeerAddress(ip(v6.addressBytes()), v6.port());
    };
  }

  /** Convert a batch of shared addresses. */
  public static List<PeerAddress> fromShared(
      List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> shared) {
    List<PeerAddress> out = new ArrayList<>(shared.size());
    for (var s : shared) {
      out.add(fromShared(s));
    }
    return out;
  }

  private static String ip(byte[] address) {
    try {
      return InetAddress.getByAddress(address).getHostAddress();
    } catch (UnknownHostException e) {
      throw new IllegalArgumentException("bad peer address length " + address.length, e);
    }
  }
}
