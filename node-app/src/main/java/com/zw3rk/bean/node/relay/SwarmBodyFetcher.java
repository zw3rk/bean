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

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifier;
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
 * <p>The per-peer transport is a pluggable {@link PeerBodyFetch}; in production a {@code
 * SwarmConnectionPool} that reuses pre-authenticated muxes (see #146). The fetch resolves
 * transitively toward the ingress (a peer holding only the header pulls the body on demand itself,
 * caching at each hop).
 */
final class SwarmBodyFetcher implements WindowedChainReader.BodyFetcher, AutoCloseable {

  /**
   * Fetch one block body from ONE peer host — a single per-peer transport attempt. The production
   * impl ({@code SwarmConnectionPool}) reuses a pooled, pre-authenticated mux; a test may inject a
   * fake. Returns empty (never throws) when that peer is down / lacks the body / times out.
   */
  @FunctionalInterface
  interface PeerBodyFetch {
    Optional<byte[]> fetch(String host, Point point);
  }

  private final Supplier<List<String>> peerHosts; // current peer hosts (6PN IPv6), from discovery
  private final PeerBodyFetch peerFetch;

  /** Production wiring: pooled, pre-authenticated per-peer muxes over the peer's fan-out port. */
  SwarmBodyFetcher(Supplier<List<String>> peerHosts, int peerPort, long networkMagic) {
    this(peerHosts, new SwarmConnectionPool(peerPort, networkMagic));
  }

  /** Test/injection seam: drive the fan-out over a supplied per-peer transport. */
  SwarmBodyFetcher(Supplier<List<String>> peerHosts, PeerBodyFetch peerFetch) {
    this.peerHosts = peerHosts;
    this.peerFetch = peerFetch;
  }

  @Override
  public Optional<byte[]> fetch(Point point) {
    for (String host : peerHosts.get()) {
      Optional<byte[]> body = peerFetch.fetch(host, point);
      if (body.isPresent()) {
        return body;
      }
    }
    return Optional.empty();
  }

  @Override
  public void close() {
    if (peerFetch instanceof AutoCloseable closeable) {
      try {
        closeable.close();
      } catch (Exception ignored) {
        // best-effort shutdown of the pooled connections
      }
    }
  }

  /**
   * Validate a single-block BlockFetch reply against the requested {@code point} and unwrap the
   * tag-24 wrapper so the window stores verbatim block bytes. Empty if the reply is not exactly the
   * requested block. Package-private so both the production dial and {@code SwarmConnectionPool}
   * share the identical verification.
   */
  static Optional<byte[]> verifiedBody(List<byte[]> blocks, Point point) {
    if (blocks.size() != 1) {
      return Optional.empty();
    }
    BlockView view = BlockView.decode(blocks.get(0));
    if (!Arrays.equals(view.headerHash(), point.hash()) || view.header().slot() != point.slotNo()) {
      return Optional.empty();
    }
    return Optional.of(FetchedBlockVerifier.verify(blocks.get(0), view.header(), point).bareBlock());
  }
}
