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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/** Scripted, socket-free contract for the neutral follow facade and pipeline helper. */
final class PipelinedFollowTest {

  @Test
  void neutralTransportAdvertisesPureInitiatorWithoutPeerSharing() {
    assertTrue(N2nFollowSessions.HANDSHAKE_INITIATOR_ONLY);
    assertEquals(0, N2nFollowSessions.HANDSHAKE_PEER_SHARING);
  }

  @Test
  void configuredTransportBoundsTimeoutsAndRequiresItsRunningSignal() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new N2nFollowSessions.Settings(2, 0, 60_000, 1, true));
    assertThrows(
        IllegalArgumentException.class,
        () -> new N2nFollowSessions.Settings(2, 10_000, -1, 1, true));
    assertThrows(
        NullPointerException.class,
        () ->
            N2nFollowSessions.configured(
                new N2nFollowSessions.Settings(2, 10_000, 60_000, 1, true),
                null,
                (BooleanSupplier) null));
  }

  @Test
  void stringFactoryEntryPointDelegatesThroughTypedEndpoint() {
    ScriptedSession session = new ScriptedSession();
    AtomicReference<PeerEndpoint> connected = new AtomicReference<>();
    N2nFollowSessionFactory factory =
        endpoint -> {
          connected.set(endpoint);
          return session;
        };

    assertSame(session, factory.connect("relay.example:3001"));
    assertEquals(new PeerEndpoint("relay.example", 3001), connected.get());
  }

  @Test
  void backlogOpensWindowThenFinalReplyFreesOneSlot() {
    ScriptedSession session = new ScriptedSession();
    session.replies.add(rollForward(1000));
    ChainSyncPipeline pipe = new ChainSyncPipeline(8);

    ChainSyncMessage first = PipelinedFollow.receive(session, pipe, Long.MIN_VALUE);

    assertTrue(first instanceof ChainSyncMessage.RollForward);
    assertEquals(8, session.sends);
    assertEquals(1, session.receives);
    assertEquals(7, pipe.inFlight());
    assertEquals(1000, pipe.peerTip());
  }

  @Test
  void awaitReplyDoesNotFreeOrRefillAWindowSlot() {
    // HC57: the second reply was a second AwaitReply, which StMustReply does not admit (only the
    // same request's Roll* may follow); it is now the request's final RollForward.
    ScriptedSession session = new ScriptedSession();
    session.replies.add(new ChainSyncMessage.AwaitReply());
    session.replies.add(rollForward(1000));
    ChainSyncPipeline pipe = new ChainSyncPipeline(4);

    PipelinedFollow.receive(session, pipe, Long.MIN_VALUE);
    assertEquals(4, session.sends);
    assertEquals(4, pipe.inFlight(), "AwaitReply frees no slot");
    PipelinedFollow.receive(session, pipe, Long.MIN_VALUE);
    assertEquals(4, session.sends, "AwaitReply refilled nothing: the window was still full");
    assertEquals(3, pipe.inFlight(), "the final reply frees exactly one slot");
  }

  @Test
  void synchronousConvenienceSendsOnceAndDrainsAwaitReplyBeforeReturning() {
    ScriptedSession session = new ScriptedSession();
    ChainSyncMessage finalReply = rollForward(1000);
    session.replies.add(new ChainSyncMessage.AwaitReply());
    session.replies.add(finalReply);

    assertSame(finalReply, session.requestNext());
    assertEquals(1, session.sends);
    assertEquals(2, session.receives);
  }

  @Test
  void explicitNonPipelinedAdapterCompletesOneRequest() {
    ChainSyncMessage finalReply = rollForward(1000);
    N2nFollowSession session = new NonPipelinedFollowAdapter(new SynchronousSession(finalReply));

    session.sendRequestNext();

    assertSame(finalReply, session.receiveNext());
  }

  @Test
  void explicitNonPipelinedAdapterRejectsSecondSendBeforeReceive() {
    N2nFollowSession session =
        new NonPipelinedFollowAdapter(new SynchronousSession(rollForward(1000)));
    session.sendRequestNext();

    assertThrows(IllegalStateException.class, session::sendRequestNext);
  }

  @Test
  void explicitNonPipelinedAdapterRejectsReceiveWithoutSend() {
    N2nFollowSession session =
        new NonPipelinedFollowAdapter(new SynchronousSession(rollForward(1000)));

    assertThrows(IllegalStateException.class, session::receiveNext);
  }

  @Test
  void explicitNonPipelinedAdapterRejectsAwaitReplyFromSynchronousDelegate() {
    N2nFollowSession session =
        new NonPipelinedFollowAdapter(new SynchronousSession(new ChainSyncMessage.AwaitReply()));
    session.sendRequestNext();

    assertThrows(ProtocolException.class, session::receiveNext);
  }

  private static ChainSyncMessage rollForward(long tipBlockNo) {
    return new ChainSyncMessage.RollForward(
        new byte[] {0}, new Tip(Point.at(tipBlockNo, new byte[32]), tipBlockNo));
  }

  private static final class ScriptedSession implements N2nFollowSession {
    final Deque<ChainSyncMessage> replies = new ArrayDeque<>();
    int sends;
    int receives;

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
      return replies.removeFirst();
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void close() {}
  }

  private static final class SynchronousSession implements NonPipelinedFollowAdapter.Delegate {
    private final ChainSyncMessage reply;

    SynchronousSession(ChainSyncMessage reply) {
      this.reply = reply;
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      throw new UnsupportedOperationException();
    }

    @Override
    public ChainSyncMessage requestNext() {
      return reply;
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void close() {}
  }
}
