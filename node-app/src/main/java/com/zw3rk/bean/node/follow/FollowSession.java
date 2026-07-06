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

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveRunner;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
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
    try (Mux mux = Mux.connectTcp(host, port, dial.handshakeTimeoutMillis())) {
      HandshakeResult handshake =
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), dial.networkMagic());
      if (!(handshake instanceof HandshakeResult.Accepted)) {
        throw new ProtocolException("upstream handshake refused: " + handshake);
      }
      KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
      if (dial.initialKeepAliveProbe()) {
        keepAlive.probe(dial.keepAliveCookie()); // fail fast on a dead dial
      }
      Thread.ofVirtual()
          .name("n2n-follow-keepalive-" + host)
          .start(
              () ->
                  KeepAliveRunner.runPeriodic(
                      keepAlive,
                      dial.keepAliveCookie(),
                      KeepAliveRunner.DEFAULT_INTERVAL_MILLIS,
                      running,
                      mux::close));
      if (txForward != null) {
        // Push inbound peer txs up to the upstream (initiator/provider; the upstream consumes +
        // validates). Ends when this connection drops, like the keepalive prober above.
        Thread.ofVirtual()
            .name("n2n-follow-tx-forward-" + host)
            .start(
                () -> {
                  try {
                    new TxSubmission2Client(mux.channel(MiniProtocolId.TX_SUBMISSION2), txForward)
                        .run();
                  } catch (RuntimeException ended) {
                    // connection dropped — the caller's reconnect loop handles it
                  }
                });
      }
      ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
      return N2nFollowEngine.run(chainSync, blockFetch, sink, policy, running, tipObserver);
    }
  }
}
