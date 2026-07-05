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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>#156</b> (B1 — leios relay outbound peering dials DIALABLE relays, not
 * undialable gossip). The fly {@code bean-relays} leios relay's PeerSharing rounds on magic-164
 * return UNDIALABLE addresses — inbound-peer ephemeral SOURCE ports, CGNAT ({@code 100.64.0.0/10})
 * addresses, SLAAC-temporary IPv6 — and the dial path had NO dialability filter, so it burned the
 * whole fan-out cap + connect threads on peers that always DIAL-FAIL (B4 telemetry: DIAL-OK=0 /
 * DIAL-FAIL 71–91).
 *
 * <p><b>Fix.</b> The DIAL side now gates every PeerSharing-learned peer through {@link
 * PublicPeerFilter#isDialablePeer} — the same PS-1 public-only address gate the ADVERTISE side
 * already used ({@code RelayPeerRegistry.knownPublicPeers}), now EXTENDED to also reject the CGNAT
 * shared range (RFC 6598 {@code 100.64.0.0/10}) and implausibly-high ephemeral SOURCE ports, and
 * now applied on the dial side (bootstrap peers are always dialled + bypass this — they are
 * operator-chosen). The always dialled bootstrap set is widened to a {@code |}-list of dialable
 * canonical-builder relays.
 *
 * <p><b>Hard limit (residual, not a bug).</b> A builder that fronts ONLY on a CGNAT address is
 * unreachable by <em>anyone</em> — bean correctly declines to waste a dial on it; that reach gap is
 * the builder's NAT, not ours, and is out of scope.
 */
final class Regression_156_relay_dial_filter {

  private static PeerAddress peer(String ipLiteral, int port) throws Exception {
    return PeerAddress.of(InetAddress.getByName(ipLiteral), port); // literal ⇒ no DNS
  }

  // ---- (a) the dial filter: accept genuinely-dialable relays, reject undialable gossip ---------

  @Test
  void dialFilterAcceptsRealRelaysAndRejectsUndialableGossip() throws Exception {
    // ACCEPT — a routable public address on a plausible stable LISTENING port (the
    // canonical-builder
    // relay class we actually want to reach).
    assertTrue(
        PublicPeerFilter.isDialablePeer(peer("203.0.113.7", 3001)),
        "public IPv4 : low listen port");
    assertTrue(
        PublicPeerFilter.isDialablePeer(peer("185.161.193.61", 6001)),
        "clio.one-style public IPv4 : 6001");
    assertTrue(
        PublicPeerFilter.isDialablePeer(peer("2606:4700:4700::1111", 3001)),
        "public IPv6 : low listen port");
    // The port just below the ephemeral floor is still a plausible listening port.
    assertTrue(
        PublicPeerFilter.isDialablePeer(
            peer("203.0.113.7", PublicPeerFilter.EPHEMERAL_PORT_FLOOR - 1)),
        "public IPv4 : the highest plausible listening port");

    // REJECT — CGNAT / RFC 6598 shared address space (100.64.0.0/10): an ISP-internal address no
    // remote peer can dial. This is the dominant undialable class magic-164 gossip returns.
    assertFalse(PublicPeerFilter.isDialablePeer(peer("100.64.0.1", 3001)), "CGNAT lower bound");
    assertFalse(
        PublicPeerFilter.isDialablePeer(peer("100.127.255.254", 6001)), "CGNAT upper bound");
    // Just OUTSIDE the /10 both sides — these are genuinely public and must NOT be rejected.
    assertTrue(PublicPeerFilter.isDialablePeer(peer("100.63.255.255", 3001)), "just below CGNAT");
    assertTrue(PublicPeerFilter.isDialablePeer(peer("100.128.0.1", 3001)), "just above CGNAT");

    // REJECT — a public address but an ephemeral SOURCE port (an inbound peer's OS-assigned source
    // tuple, never a stable listening port): dialing it back can never reach a listener.
    assertFalse(
        PublicPeerFilter.isDialablePeer(peer("203.0.113.7", 55123)),
        "public IPv4 : ephemeral source port");
    assertFalse(
        PublicPeerFilter.isDialablePeer(peer("203.0.113.7", PublicPeerFilter.EPHEMERAL_PORT_FLOOR)),
        "public IPv4 : the ephemeral floor itself is out");

    // REJECT — the private / loopback classes the base gate already caught (unchanged).
    assertFalse(PublicPeerFilter.isDialablePeer(peer("10.0.0.9", 3001)), "RFC1918");
    assertFalse(PublicPeerFilter.isDialablePeer(peer("127.0.0.1", 3001)), "loopback");
    assertFalse(PublicPeerFilter.isDialablePeer(null), "null is never dialable");
  }

  @Test
  void plausibleListeningPortRejectsEphemeralRange() {
    assertTrue(PublicPeerFilter.isPlausibleListeningPort(3001), "a real relay port");
    assertTrue(PublicPeerFilter.isPlausibleListeningPort(6001), "a real relay port");
    assertFalse(PublicPeerFilter.isPlausibleListeningPort(0), "port 0 is never a listener");
    assertFalse(
        PublicPeerFilter.isPlausibleListeningPort(49152), "IANA dynamic range is ephemeral");
    assertFalse(
        PublicPeerFilter.isPlausibleListeningPort(60999), "Linux ephemeral upper is ephemeral");
  }

  // ---- (b) the dialer drops undialable learned peers from its dial set -------------------------

  @Test
  void dialerDropsUndialableLearnedPeersKeepingOnlyDialableOnes() throws Exception {
    // A PeerSharing reply mixing dialable relays with the undialable gossip magic-164 actually
    // returns: two real public relays, a CGNAT address, an ephemeral-source-port peer, an RFC1918
    // host, and a loopback. Only the two real relays survive the dial filter.
    List<PeerAddress> learned =
        List.of(
            peer("203.0.113.7", 3001), // dialable ✓
            peer("100.64.9.9", 3001), // CGNAT ✗
            peer("198.51.100.4", 6001), // dialable ✓
            peer("198.51.100.4", 51000), // ephemeral source port ✗
            peer("10.0.0.9", 3001), // RFC1918 ✗
            peer("127.0.0.1", 3001)); // loopback ✗

    List<RelayBootstrapDialer.Peer> dialable =
        RelayBootstrapDialer.dialableLearned(learned, PublicPeerFilter::isDialablePeer);

    assertEquals(
        List.of(
            new RelayBootstrapDialer.Peer("203.0.113.7", 3001),
            new RelayBootstrapDialer.Peer("198.51.100.4", 6001)),
        dialable,
        "only genuinely-dialable learned peers reach the dial set; gossip junk is dropped");
  }

  // ---- (c) the widened bootstrap spec parses to all its dialable relays ------------------------

  @Test
  void widenedLeiosBootstrapSpecParses() {
    // The widened LEIOS_BOOTSTRAP is a |-list of dialable canonical-builder relays (the IOG hub +
    // clio.one + a live magic-164 SPO relay). RelayBootstrapDialer.parse splits on `|,`.
    String spec = "leios-node.play.dev.cardano.org:3001|185.161.193.61:6001|152.53.17.13:3010";
    List<RelayBootstrapDialer.Peer> peers = RelayBootstrapDialer.parse(spec);
    assertEquals(
        List.of(
            new RelayBootstrapDialer.Peer("leios-node.play.dev.cardano.org", 3001),
            new RelayBootstrapDialer.Peer("185.161.193.61", 6001),
            new RelayBootstrapDialer.Peer("152.53.17.13", 3010)),
        peers,
        "the widened bootstrap |-list parses to all three dialable relays");
  }
}
