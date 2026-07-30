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
package com.zw3rk.bean.node.follow;

import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.node.n2n.N2nFollowSession;
import com.zw3rk.bean.node.n2n.N2nFollowSessions;
import com.zw3rk.bean.node.n2n.PeerEndpoint;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * The shared DIAL-side follow shell (#58 W2.3): bring up ONE initiator follow connection — dial,
 * initiator handshake, periodic keepalive, an optional inbound-tx forward — and run the {@link
 * N2nFollowEngine} into {@code sink}, returning when the connection ends (Done / drop) or {@code
 * running} goes false. The caller owns the reconnect loop and its backoff (and any per-peer
 * membership guard), so this is a single connection's worth of follow.
 *
 * <p>It single-sources the dial prologue the relay's producer-follow ({@code RelayFollower.follow})
 * and swarm peer-follow ({@code RelaySwarm}) each hand-rolled. The accept-side authenticated follow
 * ({@code RelayUpstreamListener}) is a different bring-up (it accepts + runs the auth challenge)
 * and keeps its own; it shares only the {@link KeepAliveRunner} and {@link N2nFollowEngine}.
 */
public final class FollowSession {

  private static final int READ_TIMEOUT_MILLIS = 135_000;

  private FollowSession() {}

  /**
   * Dial {@code host:port}, handshake initiator-only, start the keepalive (and the tx-forward when
   * {@code txForward} is non-null) on virtual threads, and follow into {@code sink} under {@code
   * policy}. Returns the number of blocks/headers added. Throws on a dial/handshake failure or a
   * mid-follow drop — the caller's reconnect loop handles it.
   */
  public static int followOnce(
      String host,
      int port,
      FollowDial dial,
      FollowSink sink,
      FollowPolicy policy,
      TxProvider txForward,
      BooleanSupplier running) {
    return followOnce(host, port, dial, sink, policy, txForward, running, null);
  }

  /**
   * As {@link #followOnce(String, int, FollowDial, FollowSink, FollowPolicy, TxProvider,
   * BooleanSupplier)}, additionally gossiping the upstream's advertised {@link Tip} to {@code
   * tipObserver} (SW-1b — the swarm learns each sibling's leading tip from the follows it already
   * runs). {@code null} ⇒ no gossip.
   */
  public static int followOnce(
      String host,
      int port,
      FollowDial dial,
      FollowSink sink,
      FollowPolicy policy,
      TxProvider txForward,
      BooleanSupplier running,
      Consumer<Tip> tipObserver) {
    N2nFollowSessions.Settings settings =
        new N2nFollowSessions.Settings(
            dial.networkMagic(),
            dial.handshakeTimeoutMillis(),
            READ_TIMEOUT_MILLIS,
            dial.keepAliveCookie(),
            dial.initialKeepAliveProbe());
    try (N2nFollowSession session =
        N2nFollowSessions.configured(settings, txForward, running)
            .connect(new PeerEndpoint(host, port))) {
      return N2nFollowEngine.run(session, sink, policy, running, tipObserver);
    }
  }
}
