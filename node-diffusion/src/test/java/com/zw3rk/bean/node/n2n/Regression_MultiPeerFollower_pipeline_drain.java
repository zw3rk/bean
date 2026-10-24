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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NET43-1: {@link ChainSyncPipeline#drainInFlight} consumes every outstanding pipelined reply back
 * to {@code inFlight == 0} without issuing new requests, so a re-promotion's {@code findIntersect}
 * on the same channel reads the intersect response rather than a stale {@code MsgRollForward}.
 */
final class Regression_MultiPeerFollower_pipeline_drain {

  /** A scripted channel whose inbound queue backs both pipelined reads and findIntersect. */
  private static final class ScriptedChannel implements N2nFollowSession {
    final Deque<ChainSyncMessage> inbound = new ArrayDeque<>();
    int sends;
    int receives;

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      // The live channel reads the next wire message: without a drain that is a stale
      // RollForward, with a drain it is the IntersectFound the peer sent for the re-promotion.
      return inbound.removeFirst();
    }

    @Override
    public void sendRequestNext() {
      sends++;
    }

    @Override
    public ChainSyncMessage receiveNext() {
      receives++;
      return inbound.removeFirst();
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void close() {}
  }

  private static ChainSyncMessage rollForward(long tipBlockNo) {
    return new ChainSyncMessage.RollForward(
        new byte[] {0}, new Tip(Point.at(tipBlockNo, new byte[32]), tipBlockNo));
  }

  @Test
  void drainConsumesInFlightSoRepromotionIntersectIsFresh() {
    ScriptedChannel channel = new ScriptedChannel();
    ChainSyncPipeline live = new ChainSyncPipeline(2);
    channel.inbound.addLast(rollForward(1000));
    channel.inbound.addLast(rollForward(1001));
    // Prime inFlight without touching the channel: two sends outstanding.
    live.topUp(Long.MIN_VALUE);
    assertEquals(2, live.inFlight(), "setup: two pipelined replies outstanding");

    // The re-promotion's intersect answer arrives behind the stale replies.
    Point anchor = Point.at(999L, new byte[32]);
    channel.inbound.addLast(new ChainSyncMessage.IntersectFound(anchor, new Tip(anchor, 999L)));

    int sendsBefore = channel.sends;
    live.drainInFlight(channel);

    assertEquals(0, live.inFlight(), "drain consumes every outstanding reply");
    assertEquals(sendsBefore, channel.sends, "draining issues no new requests");
    assertEquals(1001L, live.peerTip(), "drained RollForwards still refresh the peer tip");

    ChainSyncMessage intersect = channel.findIntersect(List.of(anchor));
    assertTrue(
        intersect instanceof ChainSyncMessage.IntersectFound,
        "the re-promotion reads the intersect answer, not a stale RollForward, but: " + intersect);
    assertEquals(anchor, ((ChainSyncMessage.IntersectFound) intersect).point());
  }

  @Test
  void drainOnIdlePipelineReadsNothing() {
    ScriptedChannel channel = new ScriptedChannel();
    ChainSyncPipeline pipe = new ChainSyncPipeline(4);
    pipe.drainInFlight(channel);
    assertEquals(0, pipe.inFlight());
    assertEquals(0, channel.receives, "an idle pipeline never touches the channel");
  }

  @Test
  void awaitReplyDuringDrainFreesNoSlot() {
    ScriptedChannel channel = new ScriptedChannel();
    ChainSyncPipeline pipe = new ChainSyncPipeline(2);
    pipe.topUp(Long.MIN_VALUE);
    assertEquals(2, pipe.inFlight());
    channel.inbound.addLast(new ChainSyncMessage.AwaitReply());
    channel.inbound.addLast(rollForward(1000));
    channel.inbound.addLast(rollForward(1001));
    pipe.drainInFlight(channel);
    assertEquals(
        0, pipe.inFlight(), "intermediate AwaitReply holds its slot until the final reply");
    assertEquals(3, channel.receives);
  }
}
