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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.relay.RelayFleetHealthMain.Target;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Tests for the N2N adoption CLI's pure quorum-peer resolution. */
final class N2NAdoptionMainTest {

  @Test
  void iogUpstreamIsAlwaysIncluded() {
    // No extra peers → the quorum is exactly the canonical IOG upstream for the network.
    List<Target> peers = N2NAdoptionMain.resolvePeers("leios", List.of());
    assertEquals(1, peers.size());
    assertEquals("leios-node.play.dev.cardano.org", peers.get(0).host());
    assertEquals(164L, peers.get(0).magic());
  }

  @Test
  void extraPeersAreAddedToTheUpstream() {
    List<Target> peers =
        N2NAdoptionMain.resolvePeers(
            "leios", List.of("leios:149.248.207.219:3003:164", "leios:1.2.3.4:3003:164"));
    // upstream + 2 distinct relays
    assertEquals(3, peers.size());
    assertTrue(peers.stream().anyMatch(t -> t.host().equals("leios-node.play.dev.cardano.org")));
    assertTrue(peers.stream().anyMatch(t -> t.host().equals("149.248.207.219")));
    assertTrue(peers.stream().anyMatch(t -> t.host().equals("1.2.3.4")));
  }

  @Test
  void duplicateUpstreamCollapses() {
    // Passing the upstream again as an explicit --peer must not double it (dedup by host:port).
    List<Target> peers =
        N2NAdoptionMain.resolvePeers(
            "preview", List.of("preview:preview-node.play.dev.cardano.org:3001:2"));
    assertEquals(1, peers.size());
  }
}
