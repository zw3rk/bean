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
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-peer BlockFetch connections for the swarm's on-demand body pulls ({@link SwarmBodyFetcher}).
 *
 * <p>This RED-phase implementation opens a <b>fresh</b> TCP + handshake per body pull (the legacy
 * behaviour extracted from {@code SwarmBodyFetcher}); #146 replaces it with a pooled,
 * pre-authenticated mux reused across pulls.
 */
final class SwarmConnectionPool implements SwarmBodyFetcher.PeerBodyFetch, AutoCloseable {

  private static final int CONNECT_TIMEOUT_MILLIS = 5_000;

  private final int peerPort;
  private final long networkMagic;
  private final AtomicInteger connectionsOpened = new AtomicInteger();

  SwarmConnectionPool(int peerPort, long networkMagic) {
    this.peerPort = peerPort;
    this.networkMagic = networkMagic;
  }

  @Override
  public Optional<byte[]> fetch(String host, Point point) {
    try (Mux mux = Mux.connectTcp(host, peerPort, CONNECT_TIMEOUT_MILLIS)) {
      connectionsOpened.incrementAndGet();
      if (!(HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic)
          instanceof HandshakeResult.Accepted)) {
        return Optional.empty();
      }
      BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
      return SwarmBodyFetcher.verifiedBody(blockFetch.fetchRange(point, point), point);
    } catch (RuntimeException peerDownOrNoBody) {
      return Optional.empty();
    }
  }

  /** Total muxes dialed — a test seam proving the pool re-dials (RED) vs reuses (GREEN, #146). */
  int connectionsOpened() {
    return connectionsOpened.get();
  }

  @Override
  public void close() {
    // no long-lived state in the RED phase — each fetch opens and closes its own mux
  }
}
