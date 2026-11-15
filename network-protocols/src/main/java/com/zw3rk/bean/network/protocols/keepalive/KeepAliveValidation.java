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
package com.zw3rk.bean.network.protocols.keepalive;

/**
 * NET26-1: the responder-side flood bound of the KeepAlive mini-protocol. Upstream runs the
 * responder until the peer sends {@code Done} and answers every probe ({@code keepAliveServer},
 * ouroboros-network 1.2.0.0 {@code lib/Ouroboros/Network/KeepAlive.hs:106-112}); an honest client
 * waits its {@code keepAliveInterval} after each response before the next probe (10 s for
 * cardano-node, {@code Consensus/Network/NodeToNode.hs:1112} at ouroboros-consensus {@code
 * 0ce94ef21}; 1 s on bean's own producer backhaul), so a peer that streams probes back-to-back is
 * the only one that needs bounding.
 *
 * <p>HC13: the bound is therefore a RATE, not a session total. The cap used to count every probe
 * the connection ever answered, so a conforming peer on a long-lived link reached it (1 s cadence:
 * ~28 h; stock 10 s cadence: ~11.6 days) and was torn down and recorded as a protocol violator for
 * the node's own resource limit. Now at most {@link #MAX_ROUNDS} probes are answered per {@link
 * #ROUND_WINDOW_NANOS}; the counter re-arms when a window elapses. 100,000 probes an hour is ~28
 * probes a second — far above any honest cadence, so only a flood reaches it.
 */
public final class KeepAliveValidation {

  /**
   * The most probes one {@link KeepAliveServer} answers within one {@link #ROUND_WINDOW_NANOS}
   * before it ends the protocol with a {@link com.zw3rk.bean.network.protocols.ProtocolException}.
   * Answered probes are counted; the {@code Done} handshake is unaffected.
   */
  public static final int MAX_ROUNDS = 100_000;

  /** HC13: the window {@link #MAX_ROUNDS} is counted over — one hour. */
  public static final long ROUND_WINDOW_NANOS = 3_600L * 1_000_000_000L;

  private KeepAliveValidation() {}
}
