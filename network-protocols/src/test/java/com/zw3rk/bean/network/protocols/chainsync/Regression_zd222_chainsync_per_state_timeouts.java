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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD222 (owner 2026-11-10, reversing BEAN-AR-20260818-16): a peer that is not trustable gets
 * upstream's per-state ChainSync timeouts (CanAwait, then MustReply after an AwaitReply); a
 * trustable peer keeps the unbounded post-AwaitReply wait. The ranges are scaled to milliseconds
 * here; the defaults (10 s, 601..911 s) are pinned in {@link #defaultsAreUpstreams}.
 */
final class Regression_zd222_chainsync_per_state_timeouts {

  private static final ChainSyncTimeouts FAST =
      ChainSyncTimeouts.of(
          TimeUnit.MILLISECONDS.toNanos(150),
          TimeUnit.MILLISECONDS.toNanos(200),
          TimeUnit.MILLISECONDS.toNanos(200));
  private static final Tip TIP = new Tip(Point.ORIGIN, 0);

  private Mux clientMux;
  private Mux serverMux;
  private MuxChannel peer; // the scripted remote peer's end

  @BeforeEach
  void wire() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    peer = serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC);
  }

  @AfterEach
  void tearDown() {
    clientMux.close();
    serverMux.close();
  }

  private ChainSyncClient client(boolean trustable) {
    return ChainSyncClient.forPeer(clientMux.channel(MiniProtocolId.CHAIN_SYNC), trustable, FAST);
  }

  @Test
  void defaultsAreUpstreams() {
    ChainSyncTimeouts t = ChainSyncTimeouts.upstream();
    assertEquals(TimeUnit.SECONDS.toNanos(10), t.canAwaitNanos());
    for (int i = 0; i < 200; i++) {
      long mustReply = t.mustReplyNanos();
      assertTrue(
          mustReply >= TimeUnit.SECONDS.toNanos(601) && mustReply <= TimeUnit.SECONDS.toNanos(911),
          "MustReply is in 601..911 s: " + mustReply);
    }
  }

  /** (-) StMustReply: a non-trustable peer that said AwaitReply and then went quiet is dropped. */
  @Test
  @Timeout(20)
  void aQuietPeerAfterAwaitReplyTimesOutWhenNotTrustable() {
    ChainSyncClient c = client(false);
    peer.send(ChainSync.awaitReply());
    long start = System.nanoTime();
    assertThrows(MuxException.class, c::requestNext);
    assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10));
  }

  /** (-) StCanAwait: a non-trustable peer that owes a reply and sends nothing is dropped. */
  @Test
  @Timeout(20)
  void aSilentPeerTimesOutAtCanAwaitWhenNotTrustable() {
    assertThrows(MuxException.class, client(false)::requestNext);
  }

  /** (-) The pipelined live follow: AwaitReply is returned, the wait that follows is bounded. */
  @Test
  @Timeout(20)
  void theLivePipelinedReceiveIsBoundedPerState() {
    ChainSyncClient c = client(false);
    c.sendRequestNext();
    peer.send(ChainSync.awaitReply());
    assertInstanceOf(ChainSyncMessage.AwaitReply.class, c.receiveNext());
    assertThrows(MuxException.class, c::receiveNext);
  }

  /** (+) Trustable peers stay unbounded: a reply long after the non-trustable bound arrives. */
  @Test
  @Timeout(20)
  void aTrustablePeerKeepsTheUnboundedPostAwaitReplyWait() throws Exception {
    ChainSyncClient c = client(true);
    Thread slow =
        Thread.ofVirtual()
            .start(
                () -> {
                  peer.send(ChainSync.awaitReply());
                  try {
                    Thread.sleep(700); // far past MustReply (200 ms) and CanAwait (150 ms)
                  } catch (InterruptedException e) {
                    return;
                  }
                  peer.send(ChainSync.rollBackward(Point.ORIGIN, TIP));
                });
    assertInstanceOf(ChainSyncMessage.RollBackward.class, c.requestNext());
    slow.join();
  }

  /** (+) A non-trustable peer that answers within each bound is served normally. */
  @Test
  @Timeout(20)
  void aPeerThatAnswersInTimeIsServed() {
    ChainSyncClient c = client(false);
    peer.send(ChainSync.awaitReply());
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                Thread.sleep(80);
              } catch (InterruptedException e) {
                return;
              }
              peer.send(ChainSync.rollBackward(Point.ORIGIN, TIP));
            });
    assertInstanceOf(ChainSyncMessage.RollBackward.class, c.requestNext());
  }

  /** The kill switch turns the per-state timeouts off for everyone. */
  @Test
  void theSwitchTurnsTheTimeoutsOff() {
    assertTrue(ChainSyncTimeouts.enabled());
    System.setProperty(ChainSyncTimeouts.PROP_SWITCH, "off");
    try {
      assertFalse(ChainSyncTimeouts.enabled());
    } finally {
      System.clearProperty(ChainSyncTimeouts.PROP_SWITCH);
    }
  }
}
