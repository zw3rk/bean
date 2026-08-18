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
package com.zw3rk.bean.network.protocols.chainsync.regression;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * BEAN-AR-20260818-16 — a peer that owes a chain-sync reply and never sends it must not park the
 * client forever.
 *
 * <p>The mux read timeout does not cover this: it fires only on total bearer silence, and a peer
 * answering KeepAlive on another mini-protocol keeps the bearer lively while the owed
 * {@code IntersectFound}/{@code RollForward} never arrives. {@code KeepAliveClient} and
 * {@code PeerSharingClient} already bounded themselves with the timed receive primitive; chain-sync
 * and block-fetch were simply never wired to it.
 *
 * <p><b>The second test is the one that constrains the fix.</b> After {@code MsgAwaitReply} the peer
 * is at its tip and owes the {@code Roll*} only once a block exists — minutes, legitimately, on a
 * quiet chain. A blanket deadline would disconnect honest idle peers, which is a worse and far more
 * common failure than the stall being fixed, so that wait stays unbounded and this pins it.
 */
final class Regression_ar16_agency_deadline {

  private Mux clientMux;
  private Mux serverMux;

  /** A connected mux pair; the "server" end is driven by hand so it can misbehave deliberately. */
  private Mux[] pair() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    return new Mux[] {clientMux, serverMux};
  }

  @Test
  @Timeout(30)
  void aPeerThatNeverAnswersFindIntersectIsDroppedRatherThanParkedForever() throws IOException {
    Mux[] m = pair();
    // A server that reads the request and then simply never replies — the bearer stays open and
    // healthy, which is exactly why a per-read or bearer-level timeout cannot catch this.
    Thread silent =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    m[1].responderChannel(MiniProtocolId.CHAIN_SYNC).receiveItem(); // the request, verbatim
                    Thread.sleep(60_000); // outlives the deadline under test
                  } catch (Exception ignored) {
                    // teardown
                  }
                });

    // 500 ms rather than the 60 s default: the assertion is that a deadline EXISTS and fires, not
    // how long it is. Asserting on elapsed time would be flaky; asserting on the throw is not.
    ChainSyncClient client =
        new ChainSyncClient(m[0].channel(MiniProtocolId.CHAIN_SYNC), 500_000_000L);
    assertThrows(
        MuxException.class,
        () -> client.findIntersect(List.of(Point.ORIGIN)),
        "a peer that never answers findIntersect must be dropped, not awaited forever");
    silent.interrupt();
  }

  @Test
  @Timeout(30)
  void anAwaitReplyMayBeFollowedByALongLegitimateWait() throws Exception {
    Mux[] m = pair();
    var serverChannel = m[1].responderChannel(MiniProtocolId.CHAIN_SYNC);
    // The honest quiet-chain shape: reply AwaitReply promptly, then send the RollForward only after
    // a delay well beyond the agency deadline — as a peer at its tip does when no block is produced.
    Thread quietPeer =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    serverChannel.receiveItem(); // MsgRequestNext, consumed verbatim: ChainSync::decode is
                    // the CLIENT-side decoder and rejects a client->server tag.
                    serverChannel.send(ChainSync.awaitReply());
                    Thread.sleep(1_500); // 3x the deadline below
                    serverChannel.send(
                        ChainSync.rollBackward(Point.ORIGIN, new Tip(Point.ORIGIN, 0)));
                  } catch (Exception ignored) {
                    // teardown
                  }
                });

    ChainSyncClient client =
        new ChainSyncClient(m[0].channel(MiniProtocolId.CHAIN_SYNC), 500_000_000L);
    // Must NOT throw: the deadline covers the reply the peer owed immediately (the AwaitReply), and
    // must not cover the Roll* it owes only once a block exists.
    ChainSyncMessage msg = client.requestNext();
    assertInstanceOf(
        ChainSyncMessage.RollBackward.class,
        msg,
        "a peer that said AwaitReply may take as long as its chain does — bounding this would"
            + " disconnect every honest idle peer");
    quietPeer.join();
  }
}
