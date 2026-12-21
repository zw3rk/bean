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
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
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
   * <p><b>Mux 19 ({@code DemoLeiosFetch}, EB bodies) is now admitted.</b> It was excluded because
   * "EB bodies are out of scope for the 48 MiB relay" (§11) — a budget argument that measurement
   * has retired. The relay's EB store is index-only and streams chunk-wise off disk: 242.5 MiB of
   * retained EB content costs 164 KiB of heap, and serving three transactions out of a 2 MiB
   * closure allocates under 64 KiB. The machines also run 512 MB now, not the 48 MiB the note
   * assumed.
   *
   * <p>Why it must be admitted at all: our relay swarm could not serve a single EB to anyone. A
   * peer that learned of one of our announcements and asked a relay for the closure got nothing,
   * and without the closure it cannot vote on that announcement — so a distribution tier was
   * stripped of the one payload the goal depends on. Bodies reach the relay over this backhaul
   * from the producer's full Leios layer ({@code -Dcardano.bean.leios.relay.serveFull=true}).
   *
   * <p><b>DEPLOY BOTH ENDS BEFORE ARMING.</b> This widening changes zero wire bytes, but {@link
   * com.zw3rk.bean.network.mux.Mux} treats an SDU naming an id outside {@code
   * allowedProtocols} as a FATAL FRAMING VIOLATION. A relay that sends {@code
   * MsgLeiosBlockRequest} to a producer still running the old set does not merely lose the new
   * feature — it drops ChainSync, BlockFetch and the block push with it. Order: land this on the
   * producer first, then arm the relay's carriage flag, one relay before the fleet.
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
          DemoLeiosNotify.MINI_PROTOCOL_ID,
          DemoLeiosFetch.MINI_PROTOCOL_ID,
          // C-2 path 3: Peras 16/17 admitted at the framing layer; the Mux peras gate still
          // fails closed unless perasSupport was negotiated on this connection.
          MiniProtocolId.PERAS_CERT.number(),
          MiniProtocolId.PERAS_VOTE.number());

  /**
   * N-PROMO: the ids an authenticating relay admits <em>before</em> it promotes the bearer to
   * {@link #PROTOCOLS} — the handshake and the relay-auth challenge, nothing else. It equals the
   * relay listener's own pre-auth allowlist.
   *
   * <p>The producer reads the other direction of the same fact: the relay sends only on these ids
   * until it has promoted, and starts its KeepAlive probe and its chain follow only after. So the
   * first SDU the producer receives on an id outside this set proves promotion, and only then may
   * the producer start an initiator of its own ({@code MsgInit} on mini-protocol 4, the KeepAlive
   * prober, the block push). See {@link RelayUpstreamClient}.
   */
  public static final Set<Integer> PRE_AUTH_PROTOCOLS =
      Set.of(MiniProtocolId.HANDSHAKE.number(), MiniProtocolId.RELAY_UPSTREAM_AUTH.number());
}
