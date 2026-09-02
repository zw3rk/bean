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
 * A reconnecting peer must reach the live log — where votes are published — in a BOUNDED number of
 * pulls.
 *
 * <p>{@link LeiosRelayStore#notificationSource()} seeds a fresh subscription with a {@code
 * BlockOffer} (plus a {@code BlockTxsOffer}) per retained EB, and {@link DemoLeiosNotifyServer}
 * sends one notification per {@code RequestNext} — so each seeded offer costs the peer a wire round
 * trip. Seeding all {@code MAX_RETAINED_EBS} = 8192 put up to 16 384 round trips in front of a
 * peer's first vote; a vote is only useful inside its 4-slot window, so a peer that reconnected
 * could not vote on anything current. That is why the producer's {@code votesServed} stayed at 0
 * while peers dialled it and took subscriptions.
 *
 * <p>The seed is therefore bounded to the newest {@code SEED_OFFER_EBS} — everything retained stays
 * fetchable via {@code block}/{@code txs}, and an EB older than the certification window could not
 * lead to participation anyway. Log ORDER is untouched: the seed is still a strict prefix, so every
 * subscriber observes one order (Regression_leios_vote_observer_off_the_store_monitor).
 */
final class Regression_votes_are_not_stuck_behind_the_offer_seed {

  /** Mirrors {@code LeiosRelayStore.SEED_OFFER_EBS}. */
  private static final int SEED_OFFER_EBS = 32;

  private static byte[] h(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  @Test
  @Timeout(30)
  void aReconnectingPeerReachesItsFirstVoteInABoundedNumberOfPulls() throws InterruptedException {
    LeiosRelayStore store = new LeiosRelayStore();
    for (int i = 0; i < 2_000; i++) {
      store.putEb(new DemoPoint(i, h(i)), new DemoLeiosFetch.Block(List.of()));
    }
    DemoLeiosNotifyServer.Source full = store.notificationSource();
    store.putVotes(List.of(new DemoLeiosNotify.Vote(h(7), 7, new byte[48])));

    // Before the fix this needed 2 000 pulls; the seed is now bounded, so the vote is reachable.
    int pulls = 0;
    DemoLeiosNotify n = full.next();
    while (!(n instanceof DemoLeiosNotify.Votes)) {
      pulls++;
      assertTrue(
          pulls <= 2 * SEED_OFFER_EBS,
          "a vote must be reachable within the bounded seed, took " + pulls + " pulls");
      n = full.next();
    }
    DemoLeiosNotify.Votes votes = assertInstanceOf(DemoLeiosNotify.Votes.class, n);
    assertEquals(7, votes.votes().get(0).voterId());
  }

  @Test
  @Timeout(30)
  void theSeedOffersTheNEWESTEbsNotTheOldest() throws InterruptedException {
    LeiosRelayStore store = new LeiosRelayStore();
    for (int i = 0; i < 100; i++) {
      store.putEb(new DemoPoint(i, h(i)), new DemoLeiosFetch.Block(List.of()));
    }
    DemoLeiosNotifyServer.Source full = store.notificationSource();
    DemoLeiosNotify first = full.next();
    DemoLeiosNotify.BlockOffer offer =
        assertInstanceOf(DemoLeiosNotify.BlockOffer.class, first, "seed still drains first");
    assertEquals(
        100 - SEED_OFFER_EBS,
        offer.point().slot(),
        "the seed starts at the newest SEED_OFFER_EBS, not at the oldest retained EB");
  }

  @Test
  @Timeout(30)
  void everySeededEbIsStillFetchableEvenWhenNotOffered() {
    LeiosRelayStore store = new LeiosRelayStore();
    for (int i = 0; i < 100; i++) {
      store.putEb(new DemoPoint(i, h(i)), new DemoLeiosFetch.Block(List.of()));
    }
    // EB 0 is far outside the offer seed, but bounding the OFFER must not un-retain it.
    assertTrue(store.block(new DemoPoint(0, h(0))).isPresent(), "retained EBs stay fetchable");
  }
}
