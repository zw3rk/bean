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
import java.time.Duration;
import java.util.Optional;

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
 *
 * <p>TODO(S18): This class and {@link
 * com.zw3rk.bean.network.protocols.localchainsync.LocalChainSyncServer} share the same
 * chain-sync state machine. The only difference is that N2N ChainSync sends the header bytes
 * directly in RollForward (CBOR-in-CBOR wrapping is handled by the codec), while LocalChainSync
 * wraps the whole <em>block</em> in CBOR-in-CBOR. Extract the common logic (the handler state
 * machine) so both servers reuse it.
 */
public final class ChainSyncServer {

  // While holding a reply open at the tip we block on the reader's tip-change event (no polling),
  // so
  // a forged block rolls forward with ~zero added latency. This bounded timeout only caps how soon
  // we notice a peer disconnect between blocks — it does NOT add latency to the announce path.
  private static final Duration LIVENESS_RECHECK = Duration.ofSeconds(1);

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
      // The peer has caught up to our tip. Enter MustReply: send AwaitReply, then hold the reply
      // open until our chain grows and roll forward. We keep agency here and must NOT loop back to
      // receive — the client is already blocked waiting for our roll, so receiving would deadlock
      // both sides (review H-3). awaitNextHeader returns null only if the peer disconnects.
      channel.send(ChainSync.awaitReply());
      header = awaitNextHeader();
      if (header == null) {
        return;
      }
    }
    cursor = header.point();
    channel.send(ChainSync.rollForward(header.header(), reader.tip()));
  }

  /**
   * Block until a header past the cursor is available, or the channel closes — <b>event-driven</b>:
   * the reader wakes us the instant our chain grows (no polling), so we roll the new block forward
   * immediately. {@link #LIVENESS_RECHECK} only bounds how soon we re-check {@link
   * MuxChannel#isOpen} to notice a peer that disconnected while we were parked; it adds no latency
   * to the roll-forward.
   */
  private ChainReader.ServedHeader awaitNextHeader() {
    while (channel.isOpen()) {
      Optional<ChainReader.ServedHeader> header = reader.awaitNextHeader(cursor, LIVENESS_RECHECK);
      if (header.isPresent()) {
        return header.get();
      }
    }
    return null;
  }
}
