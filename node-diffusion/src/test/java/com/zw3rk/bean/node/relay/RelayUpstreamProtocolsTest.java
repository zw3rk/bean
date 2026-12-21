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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The authenticated producer↔relay backhaul admits {@code DemoLeiosNotify} (mux 18, votes) and,
 * since the relay gained a disk-backed EB store, {@code DemoLeiosFetch} (mux 19, bodies).
 *
 * <p>Mux 19 was excluded on a budget argument — "EB bodies are out of scope for the 48 MiB relay"
 * (§11) — that measurement retired: the relay's store is index-only and streams chunk-wise, so
 * 242.5 MiB of retained EB content costs 164 KiB of heap. Without it the swarm could not serve a
 * single EB to anyone, and a peer that cannot fetch a closure cannot vote on the announcement.
 */
final class RelayUpstreamProtocolsTest {

  @Test
  void theBackhaulAdmitsBothLeiosMiniProtocols() {
    assertTrue(
        RelayUpstreamProtocols.PROTOCOLS.contains(DemoLeiosNotify.MINI_PROTOCOL_ID),
        "mux 18 (votes) must be admitted on the authenticated backhaul");
    assertTrue(
        RelayUpstreamProtocols.PROTOCOLS.contains(DemoLeiosFetch.MINI_PROTOCOL_ID),
        "mux 19 (EB bodies) must be admitted so the relay can carry closures for the swarm");
  }

  @Test
  void theBackhaulAdmitsNothingBeyondItsDeclaredSet() {
    // The deploy-order hazard this set carries: Mux treats an SDU naming an id outside
    // allowedProtocols as a FATAL framing violation, so a widening that reaches only one end drops
    // ChainSync, BlockFetch and the block push along with the new feature. Pinning the exact set
    // makes any future widening a deliberate, reviewed edit rather than an incidental one.
    assertEquals(
        Set.of(
            MiniProtocolId.HANDSHAKE.number(),
            MiniProtocolId.CHAIN_SYNC.number(),
            MiniProtocolId.BLOCK_FETCH.number(),
            MiniProtocolId.TX_SUBMISSION2.number(),
            MiniProtocolId.KEEP_ALIVE.number(),
            MiniProtocolId.RELAY_UPSTREAM_AUTH.number(),
            MiniProtocolId.RELAY_BLOCK_PUSH.number(),
            DemoLeiosNotify.MINI_PROTOCOL_ID,
            DemoLeiosFetch.MINI_PROTOCOL_ID,
            MiniProtocolId.PERAS_CERT.number(),
            MiniProtocolId.PERAS_VOTE.number()),
        RelayUpstreamProtocols.PROTOCOLS,
        "the backhaul's admitted set changed — both ends must ship before anything uses it");
  }
}
