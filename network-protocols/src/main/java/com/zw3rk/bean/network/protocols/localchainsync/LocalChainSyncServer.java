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
package com.zw3rk.bean.network.protocols.localchainsync;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncRequest;

/**
 * The responder side of the Node-to-Client <b>LocalChainSync</b> (mini-protocol 5). It is the same
 * chain-sync state machine as N2N {@link com.zw3rk.bean.network.protocols.chainsync
 * .ChainSyncServer} — reusing the {@link ChainSync} codec — but {@code RollForward} carries the
 * whole <b>block</b> (not just the header) that a local client such as {@code cardano-db-sync}
 * follows: {@code [2, #6.24(bytes .cbor block), tip]} (the block CBOR-in-CBOR wrapped, as
 * ouroboros-consensus' {@code SerialiseNodeToClient (CardanoBlock)} = {@code wrapCBORinCBOR}).
 *
 * <p>findIntersect positions the cursor; the first requestNext after it rolls the client back to
 * the intersection; subsequent requestNexts roll forward block-by-block, or AwaitReply at the tip
 * until the chain grows. Run on its own virtual thread; returns when the client is done or the
 * channel closes.
 */
public final class LocalChainSyncServer {

  /** Poll cadence while holding a reply open at the tip, waiting for the chain to grow. */
  private static final long TIP_POLL_MILLIS = 50;

  private final MuxChannel channel;
  private final ChainReader reader;
  private Point cursor = Point.ORIGIN;
  private boolean rollbackPending;

  public LocalChainSyncServer(MuxChannel channel, ChainReader reader) {
    this.channel = channel;
    this.reader = reader;
  }

  /** Serve requests until the client is done or the channel closes. */
  public void run() {
    while (true) {
      ChainSyncRequest request;
      try {
        request = channel.receive(ChainSync::decodeRequest);
      } catch (MuxException closed) {
        return; // client disconnected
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
    rollbackPending = true; // the client must be rolled back to the intersection first
    channel.send(ChainSync.intersectFound(intersection, reader.tip()));
  }

  private void handleNext() {
    if (rollbackPending) {
      rollbackPending = false;
      channel.send(ChainSync.rollBackward(cursor, reader.tip()));
      return;
    }
    ChainReader.ServedHeader next = reader.nextHeader(cursor).orElse(null);
    if (next == null) {
      // Caught up to our tip: AwaitReply, then hold the reply open until the chain grows (we keep
      // agency, so we must not loop back to receive — that would deadlock both sides).
      channel.send(ChainSync.awaitReply());
      next = awaitNext();
      if (next == null) {
        return;
      }
    }
    cursor = next.point();
    channel.send(ChainSync.rollForward(wrappedBlock(next.point()), reader.tip()));
  }

  /** The whole block at {@code point}, CBOR-in-CBOR (tag 24) wrapped for the wire. */
  private byte[] wrappedBlock(Point point) {
    byte[] block =
        reader
            .block(point)
            .orElseThrow(() -> new MuxException("LocalChainSync: no block at " + point));
    return new CborWriter().writeCborInCbor(block).toByteArray();
  }

  /** Block (polling) until a block past the cursor is available, or the channel closes. */
  private ChainReader.ServedHeader awaitNext() {
    while (channel.isOpen()) {
      ChainReader.ServedHeader next = reader.nextHeader(cursor).orElse(null);
      if (next != null) {
        return next;
      }
      try {
        Thread.sleep(TIP_POLL_MILLIS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return null;
      }
    }
    return null;
  }
}
