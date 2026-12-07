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
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * F2 / P25: a LeiosNotify subscription is opened at handshake but pulled only after RequestNext, so
 * a peer that stays up on KeepAlive pinned every later notification through its cursor. The backlog
 * of one subscription is now bounded (by weight: one per notification, one per vote), and a
 * subscriber past the bound is dropped. Bean-internal resource bound of the Leios demo relay; the
 * Haskell node has no counterpart (cardano-ledger a8202cd7f3 and conway-1.22.1.0 carry no
 * LeiosNotify relay store), so there is no upstream rule to cite.
 */
final class LeiosRelayStoreBacklogBoundTest {

  private static void close(DemoLeiosNotifyServer.Source source) {
    try {
      ((AutoCloseable) source).close();
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private static List<DemoLeiosNotify.Vote> votes(int n, int tag) {
    List<DemoLeiosNotify.Vote> out = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      byte[] sig = new byte[48];
      sig[0] = (byte) tag;
      sig[1] = (byte) (tag >> 8);
      sig[2] = (byte) i;
      sig[3] = (byte) (i >> 8);
      out.add(new DemoLeiosNotify.Vote(new byte[32], i, sig));
    }
    return out;
  }

  /** Red before the fix: an idle subscription kept every later vote batch and was never dropped. */
  @Test
  void anIdleSubscriberPastTheBacklogBoundIsDropped() {
    LeiosRelayStore store = new LeiosRelayStore(System::currentTimeMillis, 1L << 20, 100);
    DemoLeiosNotifyServer.Source idle = store.notificationSource();
    for (int batch = 0; batch < 20; batch++) {
      store.putVotes(votes(10, batch)); // weight 10 each: 200 > 100
    }
    assertThrows(DemoLeiosNotifyServer.SubscriptionDroppedException.class, idle::next);
  }

  /** The valid neighbour: a subscriber that pulls promptly never lags and sees every batch. */
  @Test
  void aPromptSubscriberReceivesEveryBatchInOrder() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore(System::currentTimeMillis, 1L << 20, 100);
    DemoLeiosNotifyServer.Source prompt = store.notificationSource();
    for (int batch = 0; batch < 50; batch++) {
      store.putVotes(votes(10, batch));
      DemoLeiosNotify got = prompt.next();
      assertEquals(10, ((DemoLeiosNotify.Votes) got).votes().size());
    }
  }

  /**
   * Red before the fix: a subscription dropped for lag was never counted as closed, so the open
   * gauge over-counted one per dropped peer. The Haskell node has no LeiosNotify relay store.
   */
  @Test
  void aDroppedThenClosedSubscriptionLeavesTheOpenGaugeAtZero() {
    LeiosRelayStore store = new LeiosRelayStore(System::currentTimeMillis, 1L << 20, 100);
    DemoLeiosNotifyServer.Source idle = store.notificationSource();
    for (int batch = 0; batch < 20; batch++) {
      store.putVotes(votes(10, batch));
    }
    assertThrows(DemoLeiosNotifyServer.SubscriptionDroppedException.class, idle::next);
    close(idle);
    close(idle); // idempotent
    assertEquals(0, store.subscriptionsOpen());
  }

  /** The plain-close neighbour: closing a live subscription twice counts it once. */
  @Test
  void aPlainClosedSubscriptionLeavesTheOpenGaugeAtZero() {
    LeiosRelayStore store = new LeiosRelayStore(System::currentTimeMillis, 1L << 20, 100);
    DemoLeiosNotifyServer.Source live = store.notificationSource();
    assertEquals(1, store.subscriptionsOpen());
    close(live);
    close(live);
    assertEquals(0, store.subscriptionsOpen());
  }

  /** Force collection of abandoned subscriptions, pruning via appends, until the gauge settles. */
  private static long gaugeAfterGc(LeiosRelayStore store, long expected) throws Exception {
    for (int i = 0; i < 100 && store.subscriptionsOpen() != expected; i++) {
      System.gc();
      store.putVotes(votes(1, 1000 + i)); // an append prunes collected entries
      Thread.sleep(20);
    }
    return store.subscriptionsOpen();
  }

  /** AD112 (-) and regression: a subscription collected without close() is no longer "open". */
  @Test
  void aCollectedAbandonedSubscriptionIsNotCountedOpenForever() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore(System::currentTimeMillis, 1L << 20, 100_000);
    store.notificationSource(); // abandoned: no reference kept, never closed
    assertEquals(0, gaugeAfterGc(store, 0));
  }

  /** AD112 (+): a closed-then-collected subscription is counted released exactly once. */
  @Test
  void aClosedThenCollectedSubscriptionIsNotCountedTwice() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore(System::currentTimeMillis, 1L << 20, 100_000);
    close(store.notificationSource());
    assertEquals(0, gaugeAfterGc(store, 0));
    DemoLeiosNotifyServer.Source live = store.notificationSource();
    assertEquals(1, gaugeAfterGc(store, 1));
    close(live);
  }
}
