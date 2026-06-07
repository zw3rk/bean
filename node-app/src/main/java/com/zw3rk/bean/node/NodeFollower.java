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
package com.zw3rk.bean.node;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.storage.VolatileDb;
import java.util.List;

/**
 * The M1 "talk &amp; follow" composition: over one connection, negotiate the
 * handshake, round-trip a keep-alive, learn the tip and fetch that block (storing
 * it), then follow the chain forward for a few headers. This is the integration
 * point for all four M1 mini-protocols (handshake, keep-alive, chain-sync,
 * block-fetch) plus storage — no ledger validation yet.
 */
public final class NodeFollower {

  /** What one follow run accomplished. */
  public record Summary(
      int negotiatedVersion,
      Tip tip,
      long persistedBlockNo, // -1 if nothing was persisted
      int headersFollowed,
      long lastFollowedBlockNo,
      int keepAliveCookie) {}

  private static final int KEEP_ALIVE_COOKIE = 0x1234;

  private NodeFollower() {}

  /**
   * Connect to {@code host:port} on the given network magic and run one follow
   * pass, persisting the tip block and following {@code headersToFollow} headers.
   */
  public static Summary followOnce(
      String host, int port, long networkMagic, VolatileDb db, int headersToFollow) {
    try (Mux mux = Mux.connectTcp(host, port, 10_000)) {
      HandshakeResult handshake =
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic);
      if (!(handshake instanceof HandshakeResult.Accepted accepted)) {
        throw new ProtocolException("handshake refused: " + handshake);
      }

      int cookie = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE)).probe(KEEP_ALIVE_COOKIE);

      ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      ChainSyncMessage atOrigin = chainSync.findIntersect(List.of(Point.ORIGIN));
      if (!(atOrigin instanceof ChainSyncMessage.IntersectFound found)) {
        throw new ProtocolException("origin not found: " + atOrigin);
      }
      Tip tip = found.tip();

      // Fetch and persist the tip block by its point.
      BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
      List<byte[]> blocks = blockFetch.fetchRange(tip.point(), tip.point());
      long persisted = -1;
      if (!blocks.isEmpty()) {
        db.put(tip.blockNo(), blocks.get(0));
        persisted = tip.blockNo();
      }

      // Follow forward: position at the tip, consume the cursor RollBackward,
      // then stream the next headers.
      chainSync.findIntersect(List.of(tip.point()));
      chainSync.requestNext(); // RollBackward to the intersection point
      int followed = 0;
      long lastBlockNo = tip.blockNo();
      for (int i = 0; i < headersToFollow; i++) {
        ChainSyncMessage update = chainSync.requestNext();
        if (update instanceof ChainSyncMessage.RollForward rollForward) {
          BlockHeader header = BlockHeader.decode(rollForward.header());
          if (header.isConway()) {
            lastBlockNo = header.blockNo();
            followed++;
          }
        }
        // RollBackward (a rare tip change) is simply skipped for M1.
      }

      return new Summary(accepted.version(), tip, persisted, followed, lastBlockNo, cookie);
    }
  }
}
