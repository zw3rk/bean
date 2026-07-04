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
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifier;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The intra-swarm <b>on-demand</b> body fetcher (#58 W8.3): wired as a {@link
 * WindowedChainReader.BodyFetcher} so a swarm machine — which header-only-follows its peers and
 * holds only the header for most blocks — pulls a block body via BlockFetch from a peer machine
 * <b>only when a consumer actually requests it</b> (a downstream public peer, or another machine
 * pulling transitively). The window caches the result, so a body crosses the expensive 6PN swarm
 * link <b>once, only on real demand</b> — never the eager full-block flood.
 *
 * <p>Tries the current peers in order until one serves the block (the ingress has every body; a
 * peer that holds only the header will itself pull it on demand, so the fetch resolves transitively
 * toward the ingress, caching at each hop). One short-lived connection per body pull keeps it
 * thread-safe and simple; a persistent pooled connection is a later optimization (roadmap C-items).
 */
final class SwarmBodyFetcher implements WindowedChainReader.BodyFetcher {

  private static final int CONNECT_TIMEOUT_MILLIS = 5_000;

  private final Supplier<List<String>> peerHosts; // current peer hosts (6PN IPv6), from discovery
  private final int peerPort; // the peers' relay fan-out port (they serve ChainSync + BlockFetch)
  private final long networkMagic;

  SwarmBodyFetcher(Supplier<List<String>> peerHosts, int peerPort, long networkMagic) {
    this.peerHosts = peerHosts;
    this.peerPort = peerPort;
    this.networkMagic = networkMagic;
  }

  @Override
  public Optional<byte[]> fetch(Point point) {
    for (String host : peerHosts.get()) {
      try (Mux mux = Mux.connectTcp(host, peerPort, CONNECT_TIMEOUT_MILLIS)) {
        if (!(HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic)
            instanceof HandshakeResult.Accepted)) {
          continue;
        }
        BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
        List<byte[]> blocks = blockFetch.fetchRange(point, point);
        if (blocks.size() == 1) {
          BlockView view = BlockView.decode(blocks.get(0));
          if (!Arrays.equals(view.headerHash(), point.hash())
              || view.header().slot() != point.slotNo()) {
            continue;
          }
          // Unwrap the tag-24 BlockFetch wrapper so the window stores verbatim block bytes.
          return Optional.of(
              FetchedBlockVerifier.verify(blocks.get(0), view.header(), point).bareBlock());
        }
      } catch (RuntimeException tryNextPeer) {
        // this peer is down or does not (yet) have the body — try the next peer
      }
    }
    return Optional.empty();
  }
}
