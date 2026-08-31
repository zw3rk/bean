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

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * PLAN-RELAY-leios-carriage.md §7, A3 series: {@link LeiosRelayStore#voteNotificationSource()} is
 * a votes-only view — the up-to-{@code 2 x MAX_RETAINED_EBS} offer seed {@link
 * LeiosRelayStore#notificationSource()} builds is consumed LOCALLY (no wire round-trip to the
 * caller), and the returned source still releases its underlying subscription on close.
 */
final class LeiosRelayStoreVoteSourceTest {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  @Test
  @Timeout(30)
  void voteSourceSkipsTheOfferSeedWithoutAWireRoundTrip() throws InterruptedException {
    LeiosRelayStore store = new LeiosRelayStore();
    for (int i = 0; i < 8_192; i++) {
      store.putEb(new DemoPoint(i, h(i)), new DemoLeiosFetch.Block(List.of()));
    }
    // Subscribe BEFORE publishing the vote: notificationSource()'s cursor starts at the CURRENT
    // log tail (after the 8 192 EB offers, seeded separately), so the vote below is the first thing
    // ahead of it — exactly "a peer that connects, then a vote is cast."
    DemoLeiosNotifyServer.Source votesOnly = store.voteNotificationSource();
    DemoLeiosNotify.Vote vote = new DemoLeiosNotify.Vote(h(1), 1, new byte[48]);
    store.putVotes(List.of(vote));

    DemoLeiosNotify first = votesOnly.next();

    assertTrue(first instanceof DemoLeiosNotify.Votes, "the first observable item is Votes");
    assertEquals(List.of(vote), ((DemoLeiosNotify.Votes) first).votes());
  }

  @Test
  void voteSourceCloseReleasesTheUnderlyingSubscription() {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source votesOnly = store.voteNotificationSource();

    assertTrue(votesOnly instanceof AutoCloseable, "the wrapper must be closeable to delegate");
    assertFalse(
        threwOnClose((AutoCloseable) votesOnly), "closing the votes-only view must not throw");
  }

  private static boolean threwOnClose(AutoCloseable closeable) {
    try {
      closeable.close();
      return false;
    } catch (Exception e) {
      return true;
    }
  }
}
