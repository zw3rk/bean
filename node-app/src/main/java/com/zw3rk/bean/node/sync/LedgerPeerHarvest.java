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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.peerselection.PublicAddressFilter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Harvest dialable relays from the pool-registration certificates the from-genesis fold already
 * decodes — so the trustless sync seeds its fetch pool from the chain's <em>own</em> registered
 * pool relays (a complete, geographically honest peer source), not just PeerSharing out from a few
 * EU/US backbone seeds.
 *
 * <p>Every {@link Cert.PoolRegister} carries its relays as {@code host:port} strings (decoded by
 * {@code ConwayTx.decodeRelay} for the pool-dim topology column; {@code single_host_addr} → {@code
 * ipv4:port}, {@code single_host_name} → {@code dns:port}). We parse the dialable ones into {@link
 * FromGenesisSync.Peer}s — letting the TCP connect resolve DNS — and skip the rest: {@code
 * multi_host_name} SRV relays (no port) and bare IPv6 (emitted as 32-hex, not dialable as-is). Pure
 * and side-effect-free, so the wiring (the fold sink) stays trivial to test.
 */
public final class LedgerPeerHarvest {

  private LedgerPeerHarvest() {}

  /** Every pool-registration relay string in a batch of (Shelley-onward) transactions. */
  public static List<String> poolRelays(List<Transaction> txs) {
    List<String> out = new ArrayList<>();
    for (Transaction tx : txs) {
      for (Cert cert : tx.certificates().certs()) {
        if (cert instanceof Cert.PoolRegister reg) {
          out.addAll(reg.relays());
        }
      }
    }
    return out;
  }

  /** Parse the dialable {@code host:port} relays into deduplicated peers (skip non-dialable). */
  public static List<FromGenesisSync.Peer> dialable(Collection<String> relayStrings) {
    LinkedHashSet<FromGenesisSync.Peer> peers = new LinkedHashSet<>();
    for (String s : relayStrings) {
      FromGenesisSync.Peer p = parse(s);
      if (p != null) {
        peers.add(p);
      }
    }
    return new ArrayList<>(peers);
  }

  /**
   * Parse one relay string into a dialable peer, or {@code null} if it is not directly dialable: a
   * {@code multi_host_name} (no {@code :port}), a malformed/out-of-range port, a blank host, or a
   * bare IPv6 literal (decoded as 32 hex chars — needs formatting before it can be dialed).
   */
  static FromGenesisSync.Peer parse(String relay) {
    if (relay == null) {
      return null;
    }
    int colon = relay.lastIndexOf(':');
    if (colon <= 0 || colon == relay.length() - 1) {
      return null; // no port (SRV / multi_host_name) — skip
    }
    String host = relay.substring(0, colon);
    int port;
    try {
      port = Integer.parseInt(relay.substring(colon + 1));
    } catch (NumberFormatException e) {
      return null;
    }
    if (port <= 0 || port > 65535 || host.isBlank() || isHexIpv6(host)) {
      return null;
    }
    if (!isRoutableHost(host)) {
      return null;
    }
    return new FromGenesisSync.Peer(host, port);
  }

  /**
   * False for {@code localhost} and for a dotted-quad IPv4 literal that is loopback, private,
   * link-local, CGNAT, any-local or multicast; DNS names pass (resolved at connect).
   */
  private static boolean isRoutableHost(String host) {
    if (host.equalsIgnoreCase("localhost")) {
      return false;
    }
    String[] parts = host.split("\\.", -1);
    if (parts.length != 4) {
      return true;
    }
    byte[] b = new byte[4];
    for (int i = 0; i < 4; i++) {
      if (parts[i].isEmpty()
          || parts[i].length() > 3
          || !parts[i].chars().allMatch(Character::isDigit)) {
        return true; // not a literal: a DNS name
      }
      int v = Integer.parseInt(parts[i]);
      if (v > 255) {
        return true;
      }
      b[i] = (byte) v;
    }
    try {
      return PublicAddressFilter.isPublic(java.net.InetAddress.getByAddress(b));
    } catch (java.net.UnknownHostException impossible) {
      return false;
    }
  }

  /** True for a bare IPv6 literal as {@code decodeRelay} emits it: 32 hex chars, no dot. */
  private static boolean isHexIpv6(String host) {
    if (host.indexOf('.') >= 0 || host.length() != 32) {
      return false;
    }
    for (int i = 0; i < host.length(); i++) {
      if (Character.digit(host.charAt(i), 16) < 0) {
        return false;
      }
    }
    return true;
  }
}
