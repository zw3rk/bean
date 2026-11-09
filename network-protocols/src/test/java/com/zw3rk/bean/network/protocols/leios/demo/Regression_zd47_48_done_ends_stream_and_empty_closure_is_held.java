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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD47: a W36 peer's {@code MsgDone} ends the notify stream; the standing loop must learn it (it
 * used to request into the terminated protocol and sit out the 120 s inactivity watchdog). ZD48: a
 * hash-verified zero-reference EB has a trivially complete closure; it must be recorded as held, or
 * every re-offer re-arms the whole ladder.
 */
final class Regression_zd47_48_done_ends_stream_and_empty_closure_is_held {

  private static final long TIMEOUT_NANOS = 200_000_000L;

  private static LeiosEbFollower.Stats follow(
      LeiosNotifyLoopback loop, LeiosEbFollower.NotifyActivity activity, int max) {
    return LeiosEbFollower.followIntoImpl(
        loop.consumer(),
        loop.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
        new LeiosRelayStore(),
        max,
        TIMEOUT_NANOS,
        null,
        activity,
        LeiosVoteDedupGate.DISABLED,
        LeiosVoteTrace.Hop.OFF,
        WireGeneration.W36,
        null,
        null,
        new LeiosNotifyWindow(1, null),
        null);
  }

  @Test
  @Timeout(60)
  void peerDoneIsRecordedOnTheStandingActivity() throws Exception {
    try (LeiosNotifyLoopback loop = new LeiosNotifyLoopback()) {
      var producer = loop.producer();
      Thread.ofVirtual()
          .start(
              () -> {
                LeiosNotifyLoopback.readHex(producer); // RequestNext
                LeiosNotifyLoopback.sendHex(producer, LeiosNotifyLoopback.W36_DONE);
              });
      LeiosEbFollower.NotifyActivity activity = new LeiosEbFollower.NotifyActivity("peer");
      follow(loop, activity, 10);
      assertTrue(activity.peerDone.get());
    }
  }

  @Test
  @Timeout(60)
  void noNotificationConsumedLeavesTheStreamOpen() throws Exception {
    try (LeiosNotifyLoopback loop = new LeiosNotifyLoopback()) {
      LeiosEbFollower.NotifyActivity activity = new LeiosEbFollower.NotifyActivity("peer");
      follow(loop, activity, 0);
      assertFalse(activity.peerDone.get());
    }
  }

  @Test
  @Timeout(60)
  void zeroReferenceClosureIsHeldAfterThePull() throws Exception {
    try (LeiosNotifyLoopback loop = new LeiosNotifyLoopback()) {
      DemoLeiosFetch.Block empty = new DemoLeiosFetch.Block(List.of());
      DemoPoint point = new DemoPoint(7, empty.computeEbHash());
      LeiosRelayStore store = new LeiosRelayStore();
      assertFalse(store.hasTxs(point));
      int pulled =
          LeiosEbFollower.pullClosure(
              loop.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
              point,
              empty,
              store,
              TIMEOUT_NANOS,
              Long.MAX_VALUE);
      assertEquals(0, pulled);
      assertTrue(store.hasTxs(point), "an empty closure is complete");
    }
  }

  @Test
  @Timeout(60)
  void unansweredNonEmptyClosureIsNotHeld() throws Exception {
    try (LeiosNotifyLoopback loop = new LeiosNotifyLoopback()) {
      loop.server.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID); // exists, never answers
      DemoLeiosFetch.Block eb =
          new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(new byte[32], 10)));
      DemoPoint point = new DemoPoint(8, eb.computeEbHash());
      LeiosRelayStore store = new LeiosRelayStore();
      LeiosEbFollower.pullClosure(
          loop.client.channel(DemoLeiosFetch.MINI_PROTOCOL_ID),
          point,
          eb,
          store,
          TIMEOUT_NANOS,
          Long.MAX_VALUE);
      assertFalse(store.hasTxs(point));
    }
  }
}
