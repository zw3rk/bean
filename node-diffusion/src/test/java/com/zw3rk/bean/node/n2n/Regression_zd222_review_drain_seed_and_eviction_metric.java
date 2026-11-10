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
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncTimeoutEvictions;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncTimeouts;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD222 (review): the demotion drain seeds its first bound from the session. A drain that begins
 * right after an {@code AwaitReply} waits under {@code MustReply}, not {@code CanAwait}; and a
 * ChainSync reply timeout is counted ({@code bean_chainsync_timeout_evictions_total{state}}).
 */
final class Regression_zd222_review_drain_seed_and_eviction_metric {

  private static final long CAN_AWAIT = TimeUnit.SECONDS.toNanos(1);
  private static final long MUST_REPLY = TimeUnit.SECONDS.toNanos(5);
  private static final ChainSyncTimeouts T =
      ChainSyncTimeouts.of(CAN_AWAIT, MUST_REPLY, MUST_REPLY);
  private static final Tip TIP = new Tip(Point.at(5, new byte[32]), 5);

  /** A scripted session that records the bound of each receive. */
  private static final class Scripted implements N2nFollowSession {
    final boolean awaiting;
    final List<Long> bounds = new ArrayList<>();

    Scripted(boolean awaiting) {
      this.awaiting = awaiting;
    }

    @Override
    public boolean awaitingReply() {
      return awaiting;
    }

    @Override
    public ChainSyncMessage receiveNext(long timeoutNanos) {
      bounds.add(timeoutNanos);
      return new ChainSyncMessage.RollForward(new byte[] {0}, TIP);
    }

    @Override
    public ChainSyncMessage receiveNext() {
      throw new AssertionError("the drain must use the bounded receive");
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void sendRequestNext() {
      throw new UnsupportedOperationException();
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void close() {}
  }

  private static ChainSyncPipeline inFlight(int n) {
    ChainSyncPipeline pipe = new ChainSyncPipeline(n);
    assertEquals(n, pipe.topUp(Long.MIN_VALUE));
    return pipe;
  }

  /** (-) A drain right after an AwaitReply uses the MustReply bound; fails when seeded false. */
  @Test
  void aDrainAfterAnAwaitReplyStartsUnderMustReply() {
    Scripted session = new Scripted(true);
    inFlight(1).drainInFlight(session, T);
    assertEquals(List.of(MUST_REPLY), session.bounds);
  }

  /** (+) A drain with no AwaitReply outstanding starts under CanAwait. */
  @Test
  void aDrainWithNoAwaitReplyStartsUnderCanAwait() {
    Scripted session = new Scripted(false);
    inFlight(1).drainInFlight(session, T);
    assertEquals(List.of(CAN_AWAIT), session.bounds);
  }

  /** (-) The live client reports the AwaitReply it just received, trusted peer or not. */
  @Test
  @Timeout(20)
  void theLiveClientReportsAwaitingAfterAnAwaitReply() throws Exception {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux client = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux server = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    client.start();
    server.start();
    try {
      ChainSyncClient trusted = new ChainSyncClient(client.channel(MiniProtocolId.CHAIN_SYNC));
      server.responderChannel(MiniProtocolId.CHAIN_SYNC).send(ChainSync.awaitReply());
      assertEquals(false, trusted.awaitingReply());
      trusted.receiveNext();
      assertEquals(true, trusted.awaitingReply());
    } finally {
      client.close();
      server.close();
    }
  }

  /** (-) A reply timeout is counted under the state it timed out in. */
  @Test
  @Timeout(20)
  void aReplyTimeoutIsCountedByState() throws Exception {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux client = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux server = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    client.start();
    server.start();
    try {
      ChainSyncTimeouts fast = ChainSyncTimeouts.of(100_000_000L, 150_000_000L, 150_000_000L);
      ChainSyncClient peer =
          ChainSyncClient.forPeer(client.channel(MiniProtocolId.CHAIN_SYNC), false, fast);
      long canAwait = ChainSyncTimeoutEvictions.shared().evictions("can_await");
      long mustReply = ChainSyncTimeoutEvictions.shared().evictions("must_reply");
      assertThrows(MuxException.class, peer::receiveNext);
      assertEquals(canAwait + 1, ChainSyncTimeoutEvictions.shared().evictions("can_await"));
      server.responderChannel(MiniProtocolId.CHAIN_SYNC).send(ChainSync.awaitReply());
      peer.receiveNext();
      assertThrows(MuxException.class, peer::receiveNext);
      assertEquals(mustReply + 1, ChainSyncTimeoutEvictions.shared().evictions("must_reply"));
    } finally {
      client.close();
      server.close();
    }
  }
}
