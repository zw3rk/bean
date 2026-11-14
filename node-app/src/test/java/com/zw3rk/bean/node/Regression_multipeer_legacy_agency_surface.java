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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.node.n2n.ChainSyncPipeline;
import com.zw3rk.bean.node.n2n.N2nFollowSession;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression: the legacy {@link MultiPeerFollower.PeerSession} redeclared a combined {@code
 * requestNext}, a no-op send, and a receive that invoked the combined operation. A custom session
 * could therefore overstate a pipelined window and send while the server retained agency after
 * {@link ChainSyncMessage.AwaitReply}.
 */
final class Regression_multipeer_legacy_agency_surface {

  @Test
  void peerSessionInheritsTheMandatorySplitAgencyContract() throws Exception {
    assertSame(
        N2nFollowSession.class,
        MultiPeerFollower.PeerSession.class.getMethod("sendRequestNext").getDeclaringClass());
    assertSame(
        N2nFollowSession.class,
        MultiPeerFollower.PeerSession.class.getMethod("receiveNext").getDeclaringClass());
    assertSame(
        N2nFollowSession.class,
        MultiPeerFollower.PeerSession.class.getMethod("requestNext").getDeclaringClass());
  }

  @Test
  void pipelinedHelperIsInternalToTheFollowerPackage() throws Exception {
    int modifiers =
        MultiPeerFollower.class
            .getDeclaredMethod(
                "pipelinedReceive",
                MultiPeerFollower.PeerSession.class,
                ChainSyncPipeline.class,
                long.class)
            .getModifiers();
    assertFalse(Modifier.isPublic(modifiers), "the low-level pipelined helper is not public API");
  }

  @Test
  void awaitReplyKeepsAgencyAndTheNextStepReceivesWithoutSending() {
    // HC57: the request's final reply is a RollBackward. It used to be a server MsgDone, which
    // ChainSync does not allow (only the client sends Done) and the pipelined path now refuses.
    Point at = Point.at(1L, new byte[32]);
    SplitSession session = new SplitSession();
    session.replies.add(new ChainSyncMessage.AwaitReply());
    session.replies.add(new ChainSyncMessage.RollBackward(at, new Tip(at, 1L)));
    ChainSyncPipeline pipeline = new ChainSyncPipeline(2);

    assertInstanceOf(
        ChainSyncMessage.AwaitReply.class,
        MultiPeerFollower.pipelinedReceive(session, pipeline, Long.MIN_VALUE));
    assertEquals(2, session.sends);
    assertEquals(1, session.receives);

    assertInstanceOf(
        ChainSyncMessage.RollBackward.class,
        MultiPeerFollower.pipelinedReceive(session, pipeline, Long.MIN_VALUE));
    assertEquals(2, session.sends, "AwaitReply keeps the request in flight; send no replacement");
    assertEquals(2, session.receives);
  }

  @Test
  void synchronousConvenienceDrainsAwaitReplyWithoutSendingAgain() {
    SplitSession session = new SplitSession();
    session.replies.add(new ChainSyncMessage.AwaitReply());
    session.replies.add(new ChainSyncMessage.Done());

    assertInstanceOf(ChainSyncMessage.Done.class, session.requestNext());
    assertEquals(1, session.sends, "one in-flight request retains agency through AwaitReply");
    assertEquals(2, session.receives, "the final response completes that same request");
  }

  private static final class SplitSession implements MultiPeerFollower.PeerSession {

    private final Deque<ChainSyncMessage> replies = new ArrayDeque<>();
    private int sends;
    private int receives;

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void sendRequestNext() {
      sends++;
    }

    @Override
    public ChainSyncMessage receiveNext() {
      receives++;
      return replies.remove();
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void close() {}
  }
}
