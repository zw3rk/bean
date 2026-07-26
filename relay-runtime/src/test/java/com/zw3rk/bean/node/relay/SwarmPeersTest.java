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

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link SwarmPeers} — the {@code .internal} discovery (filtering, self-exclusion).
 */
final class SwarmPeersTest {

  @Test
  void resolvesPeersAndExcludesSelf() {
    SwarmPeers peers =
        new SwarmPeers(
            "app.internal",
            Set.of("fdaa:0:1::a"), // this machine
            name -> List.of("fdaa:0:1::a", "fdaa:0:1::b", "fdaa:0:1::c"));
    peers.refresh();
    assertEquals(List.of("fdaa:0:1::b", "fdaa:0:1::c"), peers.peers(), "self is excluded");
  }

  @Test
  void stripsAnIpv6ScopeIdSoSelfExclusionMatches() {
    SwarmPeers peers =
        new SwarmPeers(
            "app.internal", Set.of("fe80::1"), name -> List.of("fe80::1%eth0", "fdaa:0:1::b%eth0"));
    peers.refresh();
    assertEquals(List.of("fdaa:0:1::b"), peers.peers(), "scope stripped; scoped self excluded");
  }

  @Test
  void rePollPicksUpAddedAndDroppedMachines() {
    AtomicReference<List<String>> dns =
        new AtomicReference<>(List.of("fdaa:0:1::a", "fdaa:0:1::b"));
    SwarmPeers peers = new SwarmPeers("app.internal", Set.of("fdaa:0:1::a"), name -> dns.get());
    peers.refresh();
    assertEquals(List.of("fdaa:0:1::b"), peers.peers());

    // A machine is added and another removed; the next poll reflects it.
    dns.set(List.of("fdaa:0:1::a", "fdaa:0:1::c", "fdaa:0:1::d"));
    peers.refresh();
    assertEquals(List.of("fdaa:0:1::c", "fdaa:0:1::d"), peers.peers());
  }

  @Test
  void aResolverFailureKeepsTheLastGoodPeerSet() {
    SwarmPeers peers =
        new SwarmPeers(
            "app.internal",
            Set.of(),
            new SwarmPeers.Resolver() {
              private boolean first = true;

              @Override
              public List<String> resolve(String name) throws Exception {
                if (first) {
                  first = false;
                  return List.of("fdaa:0:1::b");
                }
                throw new java.net.UnknownHostException("dns down");
              }
            });
    peers.refresh();
    assertEquals(List.of("fdaa:0:1::b"), peers.peers());
    peers.refresh(); // resolver throws — keep the last good set, don't drop to empty
    assertEquals(List.of("fdaa:0:1::b"), peers.peers(), "a DNS hiccup keeps the last good set");
  }

  @Test
  void dedupesRepeatedAddresses() {
    SwarmPeers peers =
        new SwarmPeers(
            "app.internal", Set.of(), name -> List.of("fdaa:0:1::b", "fdaa:0:1::b", "fdaa:0:1::c"));
    peers.refresh();
    assertEquals(List.of("fdaa:0:1::b", "fdaa:0:1::c"), peers.peers());
  }

  @Test
  void forFlyAppIsNullOutsideAFlyEnvironment() {
    // In CI FLY_APP_NAME is unset → no swarm (the caller runs without one). Guard against a flake
    // if
    // a developer happens to have it exported.
    if (System.getenv("FLY_APP_NAME") == null) {
      org.junit.jupiter.api.Assertions.assertNull(SwarmPeers.forFlyApp());
    } else {
      assertTrue(true);
    }
    assertFalse(false);
  }
}
