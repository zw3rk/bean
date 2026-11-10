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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncTimeouts;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD222 part 1: the hot-to-warm demotion drain used to wait for every owed reply with no deadline,
 * so a demoted peer that went silent held its follow thread forever. It is now bounded by
 * upstream's per-state ChainSync timeouts (scaled to milliseconds here); expiry throws, which
 * closes and evicts the session, and a peer that answers within the bounds is drained as before.
 */
final class Regression_zd222_demotion_drain_is_bounded {

  private static final ChainSyncTimeouts FAST =
      ChainSyncTimeouts.of(
          TimeUnit.MILLISECONDS.toNanos(150),
          TimeUnit.MILLISECONDS.toNanos(200),
          TimeUnit.MILLISECONDS.toNanos(200));
  private static final Tip TIP = new Tip(Point.at(5, new byte[32]), 5);

  private Mux clientMux;
  private Mux serverMux;
  private MuxChannel peer;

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

  private N2nFollowSession session() {
    ChainSyncClient chainSync = new ChainSyncClient(clientMux.channel(MiniProtocolId.CHAIN_SYNC));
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
      public ChainSyncMessage receiveNext(long timeoutNanos) {
        return chainSync.receiveNext(timeoutNanos);
      }

      @Override
      public List<byte[]> fetchRange(Point from, Point to) {
        throw new UnsupportedOperationException();
      }

      @Override
      public void close() {}
    };
  }

  private static ChainSyncPipeline inFlight(int n) {
    ChainSyncPipeline pipe = new ChainSyncPipeline(n);
    assertEquals(n, pipe.topUp(Long.MIN_VALUE));
    return pipe;
  }

  /** (-) A demoted peer that never answers: the drain throws instead of waiting forever. */
  @Test
  @Timeout(20)
  void aSilentDemotedPeerEndsTheDrainWithAnException() {
    ChainSyncPipeline pipe = inFlight(2);
    assertThrows(MuxException.class, () -> pipe.drainInFlight(session(), FAST));
  }

  /** (-) A peer that said AwaitReply and then went quiet is bounded by MustReply. */
  @Test
  @Timeout(20)
  void aPeerQuietAfterAwaitReplyEndsTheDrain() {
    ChainSyncPipeline pipe = inFlight(1);
    peer.send(ChainSync.awaitReply());
    assertThrows(MuxException.class, () -> pipe.drainInFlight(session(), FAST));
  }

  /** (+) A peer that answers within the bounds is drained to zero. */
  @Test
  @Timeout(20)
  void aPeerThatAnswersIsDrained() {
    ChainSyncPipeline pipe = inFlight(2);
    peer.send(ChainSync.rollForward(new byte[] {0}, TIP));
    peer.send(ChainSync.awaitReply());
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                Thread.sleep(60);
              } catch (InterruptedException e) {
                return;
              }
              peer.send(ChainSync.rollForward(new byte[] {1}, TIP));
            });
    pipe.drainInFlight(session(), FAST);
    assertEquals(0, pipe.inFlight());
    assertEquals(5, pipe.peerTip());
  }
}
