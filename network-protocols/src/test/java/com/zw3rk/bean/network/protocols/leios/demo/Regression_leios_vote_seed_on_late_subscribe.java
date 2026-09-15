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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A subscription opened AFTER a vote was cast must still receive that vote.
 *
 * <p>Measured on magic-164 on 2026-09-15: the producer's only vote-egress consumer — the
 * authenticated relay backhaul — was in a reconnect loop with a p50 session lifetime of 280 ms, and
 * 73% of its sessions served zero votes. Each reconnect calls {@link
 * LeiosRelayStore#notificationSource()}, which seeds EB offers but starts the vote cursor at the
 * CURRENT log tail, so every batch published while no session happened to be pulling was skipped
 * permanently. Of 197 voted RBs in one window only 69 ever egressed; 59 of the 60 never-served
 * batches earned zero on-chain credit, against a mean of 8.17 of 10 seats for the served ones.
 *
 * <p>The batch is a single notification, so seeding it costs one item and even a sub-second session
 * drains it. Votes age out: a stale vote is useless to a certifier, so the seed is bounded by age
 * as well as by count — this test pins both the delivery and the ageing.
 */
final class Regression_leios_vote_seed_on_late_subscribe {

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  @Test
  @Timeout(30)
  void aSubscriptionOpenedAfterTheCastStillCarriesTheVote() throws InterruptedException {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotify.Vote vote = new DemoLeiosNotify.Vote(h(7), 7, new byte[48]);

    // Cast FIRST, subscribe SECOND — the reconnect case that loses votes today.
    store.putVotes(List.of(vote));
    DemoLeiosNotifyServer.Source votesOnly = store.voteNotificationSource();

    DemoLeiosNotify first = votesOnly.next();
    assertInstanceOf(DemoLeiosNotify.Votes.class, first, "the late subscriber still sees the vote");
    assertEquals(List.of(vote), ((DemoLeiosNotify.Votes) first).votes());
  }

  @Test
  @Timeout(30)
  void theSeedIsBoundedByAgeSoStaleVotesAreNotReplayed() throws InterruptedException {
    // A clock the test owns: the store must age the seed off a seam, not off wall time.
    long[] now = {1_000_000L};
    LeiosRelayStore store = new LeiosRelayStore(() -> now[0]);

    store.putVotes(List.of(new DemoLeiosNotify.Vote(h(1), 1, new byte[48])));
    now[0] += LeiosRelayStore.VOTE_SEED_MAX_AGE_MILLIS + 1; // that batch is now too old to matter
    DemoLeiosNotify.Vote fresh = new DemoLeiosNotify.Vote(h(2), 2, new byte[48]);
    store.putVotes(List.of(fresh));

    DemoLeiosNotifyServer.Source votesOnly = store.voteNotificationSource();
    DemoLeiosNotify first = votesOnly.next();

    assertEquals(
        List.of(fresh),
        ((DemoLeiosNotify.Votes) first).votes(),
        "only the in-window batch is replayed; the aged-out one is dropped");
  }

  @Test
  @Timeout(30)
  void theSeedDoesNotDuplicateVotesForASubscriberThatWasAlreadyAttached()
      throws InterruptedException {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source attached = store.voteNotificationSource();
    DemoLeiosNotify.Vote vote = new DemoLeiosNotify.Vote(h(3), 3, new byte[48]);

    store.putVotes(List.of(vote));

    assertEquals(List.of(vote), ((DemoLeiosNotify.Votes) attached.next()).votes());
    // The already-attached subscriber consumed it from the log; it must not also be seeded a copy.
    DemoLeiosNotify.Vote second = new DemoLeiosNotify.Vote(h(4), 4, new byte[48]);
    store.putVotes(List.of(second));
    assertEquals(
        List.of(second),
        ((DemoLeiosNotify.Votes) attached.next()).votes(),
        "the next item is the NEW batch, not a replay of the first");
  }

  @Test
  @Timeout(30)
  void votesServedCountsTheSeededBatchToo() throws InterruptedException {
    LeiosRelayStore store = new LeiosRelayStore();
    store.putVotes(List.of(new DemoLeiosNotify.Vote(h(5), 5, new byte[48])));

    DemoLeiosNotifyServer.Source votesOnly = store.voteNotificationSource();
    votesOnly.next();

    assertTrue(
        store.votesServed() >= 1,
        "a seeded batch is a genuine delivery and must be counted, or ops telemetry under-reports");
  }
}
