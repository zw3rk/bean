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
package com.zw3rk.bean.node.n2n;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveRunner;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/** Mux-backed constructors for the neutral N2N follow surface. */
public final class N2nFollowSessions {

  static final boolean HANDSHAKE_INITIATOR_ONLY = true;
  static final int HANDSHAKE_PEER_SHARING = 0;
  static final Set<Integer> ALLOWED_PROTOCOLS =
      Set.of(
          MiniProtocolId.HANDSHAKE.number(),
          MiniProtocolId.CHAIN_SYNC.number(),
          MiniProtocolId.BLOCK_FETCH.number(),
          MiniProtocolId.KEEP_ALIVE.number());

  private static final int CONNECT_TIMEOUT_MILLIS = 10_000;
  private static final int READ_TIMEOUT_MILLIS = 60_000;
  private static final int KEEP_ALIVE_COOKIE = 0x1234;

  private N2nFollowSessions() {}

  /**
   * Connect as a pure N2N initiator, negotiate ChainSync + BlockFetch, and keep the bearer live.
   *
   * <p>This factory deliberately advertises {@code initiatorOnly=true}: it does not start a
   * responder or tx-diffusion bundle. Active full-node duplex connections remain in the retained
   * node follower.
   */
  public static N2nFollowSessionFactory initiatorOnly(long networkMagic) {
    return endpoint -> connectInitiator(endpoint, networkMagic);
  }

  private static N2nFollowSession connectInitiator(PeerEndpoint endpoint, long networkMagic) {
    Mux mux =
        Mux.connectTcp(
            endpoint.host(),
            endpoint.port(),
            CONNECT_TIMEOUT_MILLIS,
            READ_TIMEOUT_MILLIS,
            ALLOWED_PROTOCOLS);
    HandshakeResult handshake;
    try {
      handshake =
          HandshakeClient.negotiate(
              mux.channel(MiniProtocolId.HANDSHAKE),
              networkMagic,
              HANDSHAKE_INITIATOR_ONLY,
              HANDSHAKE_PEER_SHARING);
    } catch (RuntimeException failed) {
      mux.close();
      throw failed;
    }
    if (!(handshake instanceof HandshakeResult.Accepted)) {
      mux.close();
      throw new ProtocolException("handshake refused by " + endpoint + ": " + handshake);
    }

    ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
    BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
    KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
    AtomicBoolean open = new AtomicBoolean(true);
    try {
      keepAlive.probe(KEEP_ALIVE_COOKIE);
    } catch (RuntimeException failed) {
      open.set(false);
      mux.close();
      throw failed;
    }
    Thread.ofVirtual()
        .name("n2n-follow-keepalive-" + endpoint)
        .start(
            () ->
                KeepAliveRunner.runPeriodic(
                    keepAlive,
                    KEEP_ALIVE_COOKIE,
                    KeepAliveRunner.DEFAULT_INTERVAL_MILLIS,
                    open::get,
                    mux::close));

    return new N2nFollowSession() {
      @Override
      public ChainSyncMessage findIntersect(List<Point> points) {
        return chainSync.findIntersect(points);
      }

      @Override
      public void sendRequestNext() {
        chainSync.sendRequestNext();
      }

      @Override
      public ChainSyncMessage receiveNext() {
        return chainSync.receiveNext();
      }

      @Override
      public List<byte[]> fetchRange(Point from, Point to) {
        return blockFetch.fetchRange(from, to);
      }

      @Override
      public void close() {
        if (open.compareAndSet(true, false)) {
          mux.close();
        }
      }
    };
  }
}
