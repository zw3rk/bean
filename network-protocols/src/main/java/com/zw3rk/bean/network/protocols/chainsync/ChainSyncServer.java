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
package com.zw3rk.bean.network.protocols.chainsync;

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;

/**
 * Responder side of ChainSync (we serve our chain to a peer, acting as a relay). Drives the agency
 * mirror of {@link ChainSyncClient}: answer findIntersect by positioning the peer's cursor, then
 * answer each requestNext with a roll forward/backward (or awaitReply once the peer has caught up
 * to our tip).
 *
 * <p>Per-peer state is just the cursor (the point the peer is synced to) and a one-shot "rollback
 * pending" flag: chain-sync requires that the first requestNext after a findIntersect rolls the
 * peer back to the intersection point before any roll-forward. Run {@link #run} on its own
 * (virtual) thread; it returns when the peer says it is done or the channel closes.
 */
public final class ChainSyncServer {

  private final MuxChannel channel;
  private final ChainReader reader;
  private Point cursor = Point.ORIGIN;
  private boolean rollbackPending;

  public ChainSyncServer(MuxChannel channel, ChainReader reader) {
    this.channel = channel;
    this.reader = reader;
  }

  /** Serve requests until the peer is done or the channel closes. */
  public void run() {
    while (true) {
      ChainSyncRequest request;
      try {
        request = channel.receive(ChainSync::decodeRequest);
      } catch (MuxException closed) {
        return; // peer disconnected
      }
      switch (request) {
        case ChainSyncRequest.ClientDone ignored -> {
          return;
        }
        case ChainSyncRequest.FindIntersect find -> handleIntersect(find);
        case ChainSyncRequest.RequestNext ignored -> handleNext();
      }
    }
  }

  private void handleIntersect(ChainSyncRequest.FindIntersect find) {
    Point intersection = reader.findIntersect(find.points()).orElse(null);
    if (intersection == null) {
      channel.send(ChainSync.intersectNotFound(reader.tip()));
      return;
    }
    cursor = intersection;
    rollbackPending = true; // the peer must be rolled back to the intersection first
    channel.send(ChainSync.intersectFound(intersection, reader.tip()));
  }

  private void handleNext() {
    if (rollbackPending) {
      rollbackPending = false;
      channel.send(ChainSync.rollBackward(cursor, reader.tip()));
      return;
    }
    ChainReader.ServedHeader header = reader.nextHeader(cursor).orElse(null);
    if (header == null) {
      // The peer has caught up to our tip; a full relay would now hold the reply
      // open and push the next block when it arrives (M2.7 follow-up).
      channel.send(ChainSync.awaitReply());
      return;
    }
    cursor = header.point();
    channel.send(ChainSync.rollForward(header.header(), reader.tip()));
  }
}
