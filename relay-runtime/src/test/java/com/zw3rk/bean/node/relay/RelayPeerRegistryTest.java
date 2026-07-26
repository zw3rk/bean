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
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link RelayPeerRegistry} — the relay-side inbound-peer classifier that is the
 * direct measurement of #89 (does the fly relay carry real external pools, or only its own fly-6PN
 * swarm siblings?). It consumes the exact peer labels {@code RelayServer} passes to its
 * connect/disconnect callbacks ({@code "inbound:" + remoteSocketAddress}) and answers: how many
 * DISTINCT real external peers (non-{@code fdaa:}) are pulling on the fan-out port right now.
 *
 * <p>Positive: external vs internal split, distinct-host dedup, connect/disconnect bookkeeping.
 * Negative/edge: IPv6/IPv4/hostname label shapes, malformed labels, unmatched disconnects.
 */
final class RelayPeerRegistryTest {

  // A fly-6PN sibling label (fly assigns fdaa::/16 ULA 6PN addresses) — the "internal swarm" class.
  private static String fdaa(String host, int port) {
    return "inbound:/" + host + ":" + port;
  }

  // A real external peer label (a pool dialing the public fan-out port).
  private static String external(String host, int port) {
    return "inbound:/" + host + ":" + port;
  }

  // ---- classification (fdaa: = internal fly-6PN swarm) ----------------------------------------

  @Test
  void classifiesFdaaAddressesAsInternalAndEverythingElseAsExternal() {
    assertTrue(RelayPeerRegistry.isInternal("inbound:/fdaa:0:1234::5:3001"), "fdaa ⇒ internal");
    assertTrue(
        RelayPeerRegistry.isInternal("inbound:/FDAA:0:1::2:3001"), "fdaa is case-insensitive");
    assertFalse(RelayPeerRegistry.isInternal("inbound:/1.2.3.4:3001"), "IPv4 pool ⇒ external");
    assertFalse(
        RelayPeerRegistry.isInternal("inbound:/2606:4700::1:3001"),
        "a non-fdaa IPv6 pool ⇒ external");
    assertFalse(
        RelayPeerRegistry.isInternal("inbound:/127.0.0.1:55555"),
        "loopback (socat/tunnel) ⇒ external per the plan's non-fdaa definition");
  }

  // ---- host-key extraction (distinct-peer keying strips the ephemeral port) --------------------

  @Test
  void hostKeyStripsThePortForV4V6AndHostnameLabels() {
    assertEquals("1.2.3.4", RelayPeerRegistry.hostKey("inbound:/1.2.3.4:3001"), "IPv4");
    assertEquals(
        "fdaa:0:1234::5", RelayPeerRegistry.hostKey("inbound:/fdaa:0:1234::5:3001"), "IPv6");
    assertEquals(
        "10.0.0.9",
        RelayPeerRegistry.hostKey("inbound:relay.example.org/10.0.0.9:3001"),
        "hostname/ip form keeps the resolved literal IP");
    // Two connections from the SAME host on DIFFERENT ephemeral ports share one host key.
    assertEquals(
        RelayPeerRegistry.hostKey("inbound:/1.2.3.4:40001"),
        RelayPeerRegistry.hostKey("inbound:/1.2.3.4:59999"),
        "the ephemeral source port is not part of the peer identity");
  }

  @Test
  void hostKeyToleratesMalformedLabelsWithoutThrowing() {
    // No colon at all (never happens for a real socket label, but must not blow up a heartbeat).
    assertEquals("weird", RelayPeerRegistry.hostKey("weird"));
    assertEquals("", RelayPeerRegistry.hostKey(""));
  }

  // ---- distinct external / internal counting ---------------------------------------------------

  @Test
  void countsDistinctExternalPeersPullingOnTheFanOutPort() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    reg.onConnect(external("1.2.3.4", 40001));
    reg.onConnect(external("5.6.7.8", 40002));
    RelayPeerRegistry.Snapshot s = reg.snapshot();
    assertEquals(2, s.externalPeers(), "two distinct real pools");
    assertEquals(0, s.internalPeers());
    assertEquals(2, s.activeConnections());
  }

  @Test
  void dedupesMultipleConnectionsFromOneExternalHost() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    reg.onConnect(external("1.2.3.4", 40001));
    reg.onConnect(external("1.2.3.4", 40002)); // same pool, second connection
    RelayPeerRegistry.Snapshot s = reg.snapshot();
    assertEquals(1, s.externalPeers(), "one DISTINCT external peer despite two connections");
    assertEquals(2, s.activeConnections(), "but two live connections");
  }

  @Test
  void splitsExternalPoolsFromFlySwarmSiblings() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    reg.onConnect(external("1.2.3.4", 40001)); // real pool
    reg.onConnect(fdaa("fdaa:0:1::2", 3001)); // fly-6PN sibling
    reg.onConnect(fdaa("fdaa:0:1::3", 3001)); // another sibling
    RelayPeerRegistry.Snapshot s = reg.snapshot();
    assertEquals(1, s.externalPeers(), "the retire-socat readiness number: real external peers");
    assertEquals(2, s.internalPeers(), "fly-6PN swarm siblings are internal, not external");
    assertEquals(3, s.activeConnections());
  }

  // ---- disconnect bookkeeping ------------------------------------------------------------------

  @Test
  void disconnectDecrementsAndDropsTheHostAtZero() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    reg.onConnect(external("1.2.3.4", 40001));
    reg.onConnect(external("1.2.3.4", 40002));
    reg.onDisconnect(external("1.2.3.4", 40001));
    assertEquals(1, reg.snapshot().externalPeers(), "still one distinct host (one conn left)");
    assertEquals(1, reg.snapshot().activeConnections());
    reg.onDisconnect(external("1.2.3.4", 40002));
    assertEquals(0, reg.snapshot().externalPeers(), "host dropped once its last conn closes");
    assertEquals(0, reg.snapshot().activeConnections());
  }

  @Test
  void anUnmatchedDisconnectIsANoOpNeverNegative() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    reg.onDisconnect(external("9.9.9.9", 1)); // never connected
    RelayPeerRegistry.Snapshot s = reg.snapshot();
    assertEquals(0, s.externalParkedPeers());
    assertEquals(0, s.externalPeers(), "counts never go negative");
    assertEquals(0, s.internalPeers());
    assertEquals(0, s.activeConnections());
  }

  // ---- parked-at-tip (#96): the sharpest external signal ---------------------------------------

  @Test
  void countsAnExternalPeerParkedAtTheTipButNotASwarmSibling() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    String pool = external("1.2.3.4", 40001);
    String sibling = fdaa("fdaa:0:1::2", 3001);
    reg.onConnect(pool);
    reg.onConnect(sibling);
    // Both caught up to the tip and parked awaiting the next block.
    reg.onParked(pool);
    reg.onParked(sibling);

    RelayPeerRegistry.Snapshot s = reg.snapshot();
    assertEquals(1, s.externalParkedPeers(), "the external pool parked at the tip counts");
    assertEquals(1, s.externalPeers());
    assertEquals(1, s.internalPeers());
    // A swarm sibling parked at the tip is internal — it must NOT inflate the external-parked
    // gauge.
    assertTrue(
        s.externalParkedPeers() <= s.externalPeers(),
        "ext-parked can never exceed the external-peer count");
  }

  @Test
  void unparkingClearsTheParkedCountButKeepsTheConnection() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    String pool = external("5.6.7.8", 41000);
    reg.onConnect(pool);
    reg.onParked(pool);
    assertEquals(1, reg.snapshot().externalParkedPeers(), "parked at tip");

    reg.onUnparked(pool); // the chain grew / the peer polled again — no longer parked
    RelayPeerRegistry.Snapshot s = reg.snapshot();
    assertEquals(0, s.externalParkedPeers(), "no longer parked at the tip");
    assertEquals(1, s.externalPeers(), "but still a connected external peer");
  }

  @Test
  void aParkedHostWithTwoConnectionsCountsOnceAndOneParkedConnClearsCleanly() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    String a = external("1.2.3.4", 40001);
    String b = external("1.2.3.4", 40002); // same host, second connection
    reg.onConnect(a);
    reg.onConnect(b);
    reg.onParked(a);
    reg.onParked(b);
    assertEquals(1, reg.snapshot().externalParkedPeers(), "one DISTINCT parked host despite two");

    reg.onUnparked(a);
    assertEquals(
        1, reg.snapshot().externalParkedPeers(), "still parked while its other conn is parked");
    reg.onUnparked(b);
    assertEquals(0, reg.snapshot().externalParkedPeers(), "unparked once both conns leave the tip");
  }

  @Test
  void disconnectWhileParkedDropsTheParkedMark() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    String pool = external("9.8.7.6", 42000);
    reg.onConnect(pool);
    reg.onParked(pool);
    assertEquals(1, reg.snapshot().externalParkedPeers());

    reg.onDisconnect(pool); // the peer dropped while parked at the tip
    RelayPeerRegistry.Snapshot s = reg.snapshot();
    assertEquals(0, s.externalParkedPeers(), "a parked peer that disconnects clears its mark");
    assertEquals(0, s.externalPeers());
    assertEquals(0, s.activeConnections());
  }

  // ---- known-public-peers gossip source (#98) --------------------------------------------------

  /** Render each shared PeerAddress as "ip:port" for order-independent membership assertions. */
  private static Set<String> asHostPortSet(List<PeerAddress> peers) {
    return peers.stream()
        .map(p -> p.socketAddress().getAddress().getHostAddress() + ":" + p.port())
        .collect(Collectors.toSet());
  }

  @Test
  void knownPublicPeersReturnsConnectedExternalPublicPeersWithTheirObservedPort() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    reg.onConnect(external("1.2.3.4", 40001));
    reg.onConnect(external("5.6.7.8", 40002));
    assertEquals(
        Set.of("1.2.3.4:40001", "5.6.7.8:40002"),
        asHostPortSet(reg.knownPublicPeers(10)),
        "both connected public pools are gossiped, keyed by their observed source port");
  }

  @Test
  void knownPublicPeersNeverSharesPrivateLoopbackOrSwarmSiblings() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    reg.onConnect(external("9.9.9.9", 40001)); // a real public pool — shareable
    reg.onConnect(fdaa("fdaa:0:1::2", 3001)); // fly-6PN swarm sibling — never shared
    reg.onConnect(external("127.0.0.1", 55555)); // a socat/tunnel loopback peer — never shared
    reg.onConnect(external("10.0.0.9", 40003)); // RFC1918 private — never shared
    reg.onConnect(external("192.168.1.5", 40004)); // RFC1918 private — never shared
    assertEquals(
        Set.of("9.9.9.9:40001"),
        asHostPortSet(reg.knownPublicPeers(10)),
        "only the genuinely public, dialable pool is gossiped (PS-1 filter)");
  }

  @Test
  void knownPublicPeersRespectsTheMaxCapAndZero() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    reg.onConnect(external("1.2.3.4", 40001));
    reg.onConnect(external("5.6.7.8", 40002));
    reg.onConnect(external("9.10.11.12", 40003));
    assertEquals(2, reg.knownPublicPeers(2).size(), "the max cap is respected");
    assertTrue(reg.knownPublicPeers(0).isEmpty(), "max=0 ⇒ nothing");
    assertTrue(reg.knownPublicPeers(-1).isEmpty(), "a negative max ⇒ nothing");
  }

  @Test
  void knownPublicPeersIsEmptyWhenNoPeerIsConnected() {
    assertTrue(new RelayPeerRegistry().knownPublicPeers(10).isEmpty(), "no peers ⇒ empty gossip");
  }

  @Test
  void disconnectDropsAHostFromTheGossipSourceOnItsLastConnection() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    reg.onConnect(external("1.2.3.4", 40001));
    reg.onConnect(external("1.2.3.4", 40002)); // same host, second connection
    reg.onDisconnect(external("1.2.3.4", 40001));
    assertEquals(
        Set.of("1.2.3.4:40001"),
        asHostPortSet(reg.knownPublicPeers(10)),
        "still gossiped while one connection remains (representative port kept)");
    reg.onDisconnect(external("1.2.3.4", 40002));
    assertTrue(reg.knownPublicPeers(10).isEmpty(), "dropped once its last connection closes");
  }

  @Test
  void parsePeerAddressExtractsTheIpAndPortAndToleratesMalformedLabels() {
    assertEquals(
        Set.of("1.2.3.4:40001"),
        Set.of(
            RelayPeerRegistry.parsePeerAddress("inbound:/1.2.3.4:40001")
                    .orElseThrow()
                    .socketAddress()
                    .getAddress()
                    .getHostAddress()
                + ":"
                + RelayPeerRegistry.parsePeerAddress("inbound:/1.2.3.4:40001")
                    .orElseThrow()
                    .port()),
        "a well-formed label parses to its IP + observed port");
    assertTrue(
        RelayPeerRegistry.parsePeerAddress("weird").isEmpty(), "a port-less label yields empty");
    assertTrue(RelayPeerRegistry.parsePeerAddress("").isEmpty(), "an empty label yields empty");
  }
}
