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

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * HC57: the pipelined ChainSync client counted any reply that was not an AwaitReply as a final
 * reply — an intersect reply, a server {@code MsgDone}, or a second AwaitReply for one request
 * were silently absorbed, though upstream's typed state machine cannot receive them after {@code
 * MsgRequestNext} (and bean's own synchronous {@code ChainSyncClient.requestNext} refuses them).
 * And the peer tip only ratcheted up, where upstream's pipelining reads the latest {@code
 * theirTip} (ChainSync {@code Client.hs} {@code handleNext}, ouroboros-consensus {@code
 * 0ce94ef21}).
 */
final class Regression_hc57_pipelined_chainsync_out_of_state_replies {

  private static final class Scripted implements N2nFollowSession {
    final Deque<ChainSyncMessage> replies = new ArrayDeque<>();

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void sendRequestNext() {}

    @Override
    public ChainSyncMessage receiveNext() {
      return replies.removeFirst();
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void close() {}
  }

  private static Tip tip(long blockNo) {
    return new Tip(Point.at(blockNo, new byte[32]), blockNo);
  }

  private static ChainSyncMessage rollForward(long tipBlockNo) {
    return new ChainSyncMessage.RollForward(new byte[] {0}, tip(tipBlockNo));
  }

  /** (−) Replies that do not answer MsgRequestNext are protocol violations, not final replies. */
  @Test
  void intersectRepliesAndAServerDoneAreRefused() {
    Point p = Point.at(5L, new byte[32]);
    for (ChainSyncMessage phantom :
        List.of(
            new ChainSyncMessage.IntersectFound(p, tip(5)),
            new ChainSyncMessage.IntersectNotFound(tip(5)),
            new ChainSyncMessage.Done())) {
      Scripted session = new Scripted();
      session.replies.add(phantom);
      ChainSyncPipeline pipe = new ChainSyncPipeline(4);
      assertThrows(
          ProtocolException.class,
          () -> PipelinedFollow.receive(session, pipe, Long.MIN_VALUE),
          phantom.getClass().getSimpleName());
    }
  }

  /** (−) After AwaitReply the same request owes a Roll* (StMustReply): a second AwaitReply fails. */
  @Test
  void aSecondAwaitReplyForOneRequestIsRefused() {
    Scripted session = new Scripted();
    session.replies.add(new ChainSyncMessage.AwaitReply());
    session.replies.add(new ChainSyncMessage.AwaitReply());
    ChainSyncPipeline pipe = new ChainSyncPipeline(4);
    PipelinedFollow.receive(session, pipe, Long.MIN_VALUE);
    assertThrows(
        ProtocolException.class, () -> PipelinedFollow.receive(session, pipe, Long.MIN_VALUE));
  }

  /** (−) The demotion drain applies the same rule: a phantom reply fails the drain. */
  @Test
  void theDrainRefusesAPhantomReplyToo() {
    Scripted session = new Scripted();
    session.replies.add(new ChainSyncMessage.Done());
    ChainSyncPipeline pipe = new ChainSyncPipeline(2);
    pipe.topUp(Long.MIN_VALUE);
    assertThrows(ProtocolException.class, () -> pipe.drainInFlight(session));
  }

  /** (+) Await then Roll* per request is accepted; the tip follows the latest Roll*, down too. */
  @Test
  void legalSequencesPassAndThePeerTipFollowsTheLatestRoll() {
    Scripted session = new Scripted();
    session.replies.add(rollForward(100));
    session.replies.add(new ChainSyncMessage.AwaitReply());
    session.replies.add(
        new ChainSyncMessage.RollBackward(Point.at(90L, new byte[32]), tip(95))); // peer rolled back
    session.replies.add(new ChainSyncMessage.AwaitReply());
    session.replies.add(rollForward(96));
    ChainSyncPipeline pipe = new ChainSyncPipeline(4);
    PipelinedFollow.receive(session, pipe, Long.MIN_VALUE);
    assertEquals(100, pipe.peerTip());
    PipelinedFollow.receive(session, pipe, 90);
    PipelinedFollow.receive(session, pipe, 90);
    assertEquals(95, pipe.peerTip(), "a RollBackward's lower tip is taken, not ratcheted away");
    PipelinedFollow.receive(session, pipe, 90);
    PipelinedFollow.receive(session, pipe, 90);
    assertEquals(96, pipe.peerTip());
  }
}
