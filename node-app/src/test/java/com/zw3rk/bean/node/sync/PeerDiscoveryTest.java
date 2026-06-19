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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import org.junit.jupiter.api.Test;

/**
 * PS-1 (ported from work/tx-fuzzer-hardening): the from-genesis P2P discovery must drop a
 * discovered / peer-shared address that is not routable/public, so a malicious peer cannot steer
 * the fan-out at loopback, an RFC1918 host (SSRF), a multicast group, or a victim. Every discovery
 * path funnels peer-shared {@link PeerAddress}es through {@link PeerDiscovery#toPeer}.
 */
final class PeerDiscoveryTest {

  @Test
  void toPeerDropsNonPublicDiscoveredAddresses() {
    assertNull(PeerDiscovery.toPeer(new PeerAddress.Ipv4(0x7F000001L, 3001)), "loopback 127.0.0.1");
    assertNull(PeerDiscovery.toPeer(new PeerAddress.Ipv4(0x0A000001L, 3001)), "private 10.0.0.1");
    assertNull(
        PeerDiscovery.toPeer(new PeerAddress.Ipv4(0xC0A80101L, 3001)), "private 192.168.1.1");
    assertNotNull(PeerDiscovery.toPeer(new PeerAddress.Ipv4(0x08080808L, 3001)), "public 8.8.8.8");
  }
}
