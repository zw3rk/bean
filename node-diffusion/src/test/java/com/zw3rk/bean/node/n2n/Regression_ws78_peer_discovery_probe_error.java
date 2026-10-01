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
package com.zw3rk.bean.node.n2n;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.network.mux.PeerThreadFailures;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * WS78: an {@link Error} in one peer-sharing probe is a per-connection failure — counted under
 * {@code peer-discovery-probe}, that peer gives no reply, and discovery goes on with the others.
 */
final class Regression_ws78_peer_discovery_probe_error {

  @Test
  @Timeout(20)
  void anErrorInOneProbeIsCountedAndTheOtherPeersStillAnswer() {
    long before = PeerThreadFailures.shared().failures("peer-discovery-probe");
    // The seed is queried on the caller's thread; the peers it names are probed on their own
    // threads. One of those throws.
    PeerEndpoint seed = new PeerEndpoint("10.0.0.1", 3001);
    PeerEndpoint poisoned = new PeerEndpoint("10.0.0.2", 3001);
    PeerEndpoint healthy = new PeerEndpoint("10.0.0.3", 3001);
    PeerEndpoint learned = new PeerEndpoint("10.0.0.4", 3001);
    List<PeerEndpoint> pool =
        PeerDiscovery.discoverTransitive(
            List.of(seed),
            42L,
            10,
            10,
            1000,
            (peer, magic, amount, timeout) -> {
              if (peer.equals(poisoned)) {
                throw new StackOverflowError("injected in a peer-sharing probe");
              }
              if (peer.equals(seed)) {
                return List.of(poisoned, healthy);
              }
              return peer.equals(healthy) ? List.of(learned) : List.of();
            });
    assertEquals(true, pool.contains(learned), "the healthy probe's answer is kept: " + pool);
    assertEquals(before + 1, PeerThreadFailures.shared().failures("peer-discovery-probe"));
  }
}
