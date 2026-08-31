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

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.util.Set;

/** Immutable protocol-set seam shared by the node and the standalone relay runtime. */
public final class RelayUpstreamProtocols {

  private RelayUpstreamProtocols() {}

  /**
   * Protocols admitted on the authenticated producer-to-relay duplex.
   *
   * <p>PLAN-RELAY-leios-carriage.md §1.3/§A5: {@code DemoLeiosNotify.MINI_PROTOCOL_ID} (18, the
   * demo wire's own constant — NOT {@code MiniProtocolId.LEIOS_FETCH}/{@code LEIOS_VOTES}, whose
   * numbers the demo wire does not use) is admitted so the producer can serve its cast votes over
   * this link. This is a pure allow-list widening: zero wire bytes change, and it must be deployed
   * to BOTH ends before any Leios traffic uses it — {@link com.zw3rk.bean.network.mux.Mux}
   * treats an SDU naming an id outside {@code allowedProtocols} as a fatal framing violation, so an
   * asymmetric rollout would kill the block-diffusion backhaul, not just the new feature.
   *
   * <p>Mux 19 ({@code DemoLeiosFetch}, EB bodies) is deliberately NOT admitted: this backhaul
   * carries votes only (§11 — EB bodies are out of scope for the 48 MiB relay).
   */
  public static final Set<Integer> PROTOCOLS =
      Set.of(
          MiniProtocolId.HANDSHAKE.number(),
          MiniProtocolId.CHAIN_SYNC.number(),
          MiniProtocolId.BLOCK_FETCH.number(),
          MiniProtocolId.TX_SUBMISSION2.number(),
          MiniProtocolId.KEEP_ALIVE.number(),
          MiniProtocolId.RELAY_UPSTREAM_AUTH.number(),
          MiniProtocolId.RELAY_BLOCK_PUSH.number(),
          DemoLeiosNotify.MINI_PROTOCOL_ID);
}
