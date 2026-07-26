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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.node.MultiPeerFollower;
import com.zw3rk.bean.node.n2n.ChainSyncPipeline;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression — the producer's dominant on-chain loss was forge-on-stale-tip: at a leader slot its
 * adopted tip lagged the network, so the block was born on a losing fork and orphaned (53/159 = 33
 * % of forges on the live Preview producer; lode/plan/adoption-latency.md). Root cause: the
 * multi-peer follow drove ChainSync <em>synchronously</em> — one {@code MsgRequestNext} per RTT per
 * peer ({@code MultiPeerFollower.serveWhileConnected}) — so after any stall/churn/burst it drained
 * the header backlog one block per round-trip and its candidate tip trailed the network for many
 * RTTs.
 *
 * <p>The fix pipelines ChainSync in the follow loop (a bounded in-flight window), the same pattern
 * {@code NodeFollower} already uses. This pins the property on the real seam ({@link
 * MultiPeerFollower#pipelinedReceive}): a backlog opens the whole window (many requests in flight
 * before any reply), a final reply refills exactly one slot, and an {@code AwaitReply} at the tip
 * never frees a slot (the accounting bug that would desynchronise the window).
 */
final class Regression_forge_on_fork_pipelined_chainsync {

  /**
   * A peer session that records {@code sendRequestNext}/{@code receiveNext} and scripts replies.
   */
  private static final class RecordingSession implements MultiPeerFollower.PeerSession {
    final Deque<ChainSyncMessage> replies = new ArrayDeque<>();
    int sends;
    int receives;

    @Override
    public void sendRequestNext() {
      sends++;
    }

    @Override
    public ChainSyncMessage receiveNext() {
      receives++;
      return replies.poll();
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      throw new UnsupportedOperationException();
    }

    @Override
    public ChainSyncMessage requestNext() {
      throw new UnsupportedOperationException(
          "pipelined path must use sendRequestNext/receiveNext");
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void close() {}
  }

  private static ChainSyncMessage rollForward(long tipBlockNo) {
    // The header bytes are irrelevant to the window; only the announced peer tip matters here.
    return new ChainSyncMessage.RollForward(
        new byte[] {0}, new Tip(Point.at(tipBlockNo, new byte[32]), tipBlockNo));
  }

  @Test
  void backlogOpensTheWholeWindowBeforeAnyReply() {
    RecordingSession session = new RecordingSession();
    ChainSyncPipeline pipe = new ChainSyncPipeline(8);
    // The peer is far ahead: five buffered RollForwards then the tip-await.
    for (int i = 1; i <= 5; i++) {
      session.replies.add(rollForward(1000));
    }
    session.replies.add(new ChainSyncMessage.AwaitReply());

    // First iteration: received unknown ⇒ the full window of eight requests is issued up front,
    // before we block on a single reply. Synchronous following would have sent exactly one.
    ChainSyncMessage first = MultiPeerFollower.pipelinedReceive(session, pipe, Long.MIN_VALUE);
    assertEquals(8, session.sends, "the backlog opens the full 8-deep window in one shot");
    assertEquals(1, session.receives, "…then blocks for one reply");
    assertTrue(first instanceof ChainSyncMessage.RollForward);
    assertEquals(7, pipe.inFlight(), "one reply consumed ⇒ seven still in flight");
  }

  @Test
  void finalReplyRefillsExactlyOneSlotAndAwaitReplyRefillsNone() {
    RecordingSession session = new RecordingSession();
    ChainSyncPipeline pipe = new ChainSyncPipeline(4);
    session.replies.add(rollForward(1000)); // #1 final reply
    session.replies.add(rollForward(1000)); // #2 final reply
    session.replies.add(new ChainSyncMessage.AwaitReply()); // reached the tip
    session.replies.add(new ChainSyncMessage.AwaitReply()); // still at the tip

    // Iteration 1: the window opens to depth (4 sends); a RollForward frees one slot ⇒ 3 in flight.
    MultiPeerFollower.pipelinedReceive(session, pipe, Long.MIN_VALUE);
    assertEquals(4, session.sends);
    assertEquals(3, pipe.inFlight());
    // Iteration 2: refill the one freed slot (1 send); another RollForward frees one ⇒ 3 in flight.
    MultiPeerFollower.pipelinedReceive(session, pipe, Long.MIN_VALUE);
    assertEquals(5, session.sends, "a final reply refills exactly one slot");
    assertEquals(3, pipe.inFlight());
    // Iteration 3: refill iteration-2's freed slot (1 send ⇒ 6). The reply is an AwaitReply, which
    // is intermediate — it must NOT free a slot, so the window stays full at depth.
    ChainSyncMessage third = MultiPeerFollower.pipelinedReceive(session, pipe, Long.MIN_VALUE);
    assertTrue(third instanceof ChainSyncMessage.AwaitReply);
    assertEquals(6, session.sends);
    assertEquals(4, pipe.inFlight(), "AwaitReply freed no slot ⇒ the window is held full");
    // Iteration 4: the window is already full and the prior reply freed nothing ⇒ zero new sends.
    MultiPeerFollower.pipelinedReceive(session, pipe, Long.MIN_VALUE);
    assertEquals(6, session.sends, "AwaitReply frees no slot ⇒ nothing to refill");
    assertTrue(pipe.inFlight() <= pipe.depth(), "the window never exceeds depth");
  }
}
