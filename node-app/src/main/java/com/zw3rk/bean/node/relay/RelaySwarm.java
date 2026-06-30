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
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * The fly.io diffusion swarm (#58 W8): each relay machine <b>header-only-follows</b> every other
 * machine in the app (discovered by {@link SwarmPeers}) into the <b>shared</b> {@link
 * WindowedChainReader}, so a chain entering at any single ingress (the one machine the producer's
 * anycast IPv4 reached) floods the mesh as cheap headers. Bodies are NOT pushed — they are pulled
 * on demand by the window's {@link SwarmBodyFetcher} only when a downstream peer asks (W8.3,
 * traffic-minimizing). Per-machine connections ride the private 6PN net, so they need no
 * producer-auth.
 *
 * <p>Membership is dynamic: a manager loop reconciles the followed set with the latest discovery,
 * so a machine added (scale-up / restart) is followed within a poll, and a departed one's follower
 * ends when its connection drops. Reuses {@link RelayFollower#syncHeadersInto} for the header
 * pipeline.
 */
final class RelaySwarm implements AutoCloseable {

  private static final int CONNECT_TIMEOUT_MILLIS = 5_000;
  private static final long RECONNECT_BACKOFF_MILLIS = 3_000;
  private static final long RECONCILE_INTERVAL_MILLIS = 5_000;
  private static final long DISCOVERY_POLL_MILLIS = 15_000;
  private static final int KEEP_ALIVE_COOKIE = 0x5357; // "SW"
  private static final long KEEP_ALIVE_INTERVAL_MILLIS = 20_000;

  private final SwarmPeers peers;
  private final int peerPort; // the peers' relay fan-out port (they serve ChainSync there)
  private final long networkMagic;
  private final WindowedChainReader window;
  private final BooleanSupplier running;

  RelaySwarm(
      SwarmPeers peers,
      int peerPort,
      long networkMagic,
      WindowedChainReader window,
      BooleanSupplier running) {
    this.peers = peers;
    this.peerPort = peerPort;
    this.networkMagic = networkMagic;
    this.window = window;
    this.running = running;
  }

  /** Start discovery + the per-peer header-follow manager (both on virtual threads). */
  void start() {
    peers.start(DISCOVERY_POLL_MILLIS, running);
    Thread.ofVirtual().name("swarm-manager").start(this::manage);
  }

  @Override
  public void close() {
    // running goes false in the owner (RelayService); the follow loops then drain on their next
    // reconnect/membership check. Nothing to release here (no owned sockets at this level).
  }

  /** Reconcile the followed set with the latest discovery: one header-follow per current peer. */
  private void manage() {
    Map<String, Thread> followers = new HashMap<>();
    while (running.getAsBoolean()) {
      for (String host : peers.peers()) {
        Thread existing = followers.get(host);
        if (existing == null || !existing.isAlive()) {
          followers.put(host, startFollower(host));
        }
      }
      followers.values().removeIf(t -> !t.isAlive()); // let a departed-then-returned peer restart
      try {
        Thread.sleep(RECONCILE_INTERVAL_MILLIS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  /** A header-only follow of one peer machine: reconnect while it is running + still a peer. */
  private Thread startFollower(String host) {
    return Thread.ofVirtual()
        .name("swarm-follow-" + host)
        .start(
            () -> {
              while (running.getAsBoolean() && peers.peers().contains(host)) {
                try (Mux mux = Mux.connectTcp(host, peerPort, CONNECT_TIMEOUT_MILLIS)) {
                  if (!(HandshakeClient.negotiate(
                          mux.channel(MiniProtocolId.HANDSHAKE), networkMagic)
                      instanceof HandshakeResult.Accepted)) {
                    throw new com.zw3rk.bean.network.protocols.ProtocolException(
                        "swarm peer handshake refused: " + host);
                  }
                  KeepAliveClient keepAlive =
                      new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
                  Thread.ofVirtual()
                      .name("swarm-keepalive-" + host)
                      .start(() -> periodicKeepAlive(keepAlive));
                  // Headers only — no BlockFetch; bodies are pulled on demand by SwarmBodyFetcher.
                  RelayFollower.syncHeadersInto(
                      new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC)), window, running);
                } catch (RuntimeException dropped) {
                  // connection dropped / handshake refused — fall through to the backoff
                }
                // ALWAYS back off before reconnecting — not only after an exception. A peer with no
                // chain yet (e.g. a freshly-deployed swarm before any producer connects) makes
                // syncHeadersInto RETURN promptly (empty/Done), and reconnecting with no delay
                // would
                // busy-loop (CPU + log spam + connection churn). Rate-limit every reconnect.
                if (!running.getAsBoolean()) {
                  return;
                }
                sleep(RECONNECT_BACKOFF_MILLIS);
              }
            });
  }

  private void periodicKeepAlive(KeepAliveClient keepAlive) {
    try {
      while (running.getAsBoolean()) {
        Thread.sleep(KEEP_ALIVE_INTERVAL_MILLIS);
        keepAlive.probe(KEEP_ALIVE_COOKIE);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException ended) {
      // connection dropped — end the prober quietly
    }
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
