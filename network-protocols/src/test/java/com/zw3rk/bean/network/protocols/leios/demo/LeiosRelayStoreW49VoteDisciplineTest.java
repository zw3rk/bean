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

import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * What a W49 LeiosNotify subscriber is sent of the store's votes: only what its receiver accepts on
 * that connection. Upstream's client ({@code checkLeiosVotes}, ouroboros-consensus {@code a65b396b}
 * {@code MiniProtocol/LeiosNotify/Client/State.hs:469-480}) drops the whole connection on a vote
 * for an RB this peer never announced to it ({@code ExnLeiosVoteWithoutAnnouncement}) and on a
 * second vote of one seat in one slot ({@code ExnLeiosRepeatedVote}).
 *
 * <p>Regression (w49devnet run 20261204-214052): bean sent its own vote twice on one connection
 * (cast, then the echo a peer relayed back) and seeded votes without their announcements; the two
 * cardano-nodes dropped bean 27 times. W42 (magic 164) subscriptions are unchanged.
 */
final class LeiosRelayStoreW49VoteDisciplineTest {

  private static DemoLeiosNotify.BlockAnnouncement announcement() throws IOException {
    try (InputStream in =
        LeiosRelayStoreW49VoteDisciplineTest.class.getResourceAsStream(
            "/leios/notify-w32-announcement-rb51942.cbor")) {
      return assertInstanceOf(
          DemoLeiosNotify.BlockAnnouncement.class, DemoLeiosNotify.decode(in.readAllBytes()));
    }
  }

  /** The hash the announcement's votes name: the announcing RB's header hash. */
  private static byte[] rbHashOf(DemoLeiosNotify.BlockAnnouncement a) {
    return BlockHeader.decode(a.rbHeader()).headerHash();
  }

  private static DemoLeiosNotify.Vote vote(byte[] rbHash, int seat, int sigSeed) {
    byte[] sig = new byte[48];
    Arrays.fill(sig, (byte) sigSeed);
    return new DemoLeiosNotify.Vote(rbHash, seat, sig);
  }

  private static DemoLeiosNotify.Votes batch(DemoLeiosNotify.Vote... votes) {
    return new DemoLeiosNotify.Votes(List.of(votes));
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+/-) W49: a vote goes out after its announcement, once per (slot, seat)")
  void w49VoteAfterAnnouncementOncePerSeat() throws Exception {
    DemoLeiosNotify.BlockAnnouncement a = announcement();
    byte[] rb = rbHashOf(a);
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W49);

    store.putAnnouncement(a);
    store.putVotes(List.of(vote(rb, 2, 7))); // our own vote
    store.putVotes(List.of(vote(rb, 2, 7))); // the echo a peer relays back
    store.putVotes(List.of(vote(rb, 0, 9), vote(rb, 2, 7))); // a new seat, and the echo again

    assertEquals(a, sub.next(), "the announcement first");
    assertEquals(
        batch(vote(rb, 2, 7), vote(rb, 0, 9)),
        sub.next(),
        "seat 2 once, then seat 0, in one W49 message; both repeats of seat 2 are cut out");
    assertEquals(2, store.votesWithheldRepeated());
    assertEquals(0, store.votesWithheldUnannounced());
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) W49: a seeded vote whose announcement never went out here is withheld")
  void w49SeededVoteWithoutAnnouncementIsWithheld() throws Exception {
    DemoLeiosNotify.BlockAnnouncement a = announcement();
    byte[] rb = rbHashOf(a);
    byte[] otherRb = new byte[32];
    Arrays.fill(otherRb, (byte) 0x5a);
    LeiosRelayStore store = new LeiosRelayStore();
    store.putVotes(List.of(vote(otherRb, 1, 3))); // published before the subscriber came
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W49);

    store.putAnnouncement(a);
    store.putVotes(List.of(vote(rb, 1, 4)));

    assertEquals(a, sub.next(), "the seeded vote is withheld; the announcement comes first");
    assertEquals(batch(vote(rb, 1, 4)), sub.next());
    assertEquals(1, store.votesWithheldUnannounced());
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(=) W42: the seed and the repeat still go out, as before")
  void w42IsUnchanged() throws Exception {
    DemoLeiosNotify.BlockAnnouncement a = announcement();
    byte[] rb = rbHashOf(a);
    LeiosRelayStore store = new LeiosRelayStore();
    store.putVotes(List.of(vote(rb, 1, 3)));
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W42);
    store.putVotes(List.of(vote(rb, 1, 3)));

    assertEquals(batch(vote(rb, 1, 3)), sub.next(), "seeded, before any announcement");
    assertEquals(batch(vote(rb, 1, 3)), sub.next(), "the repeat");
    assertEquals(0, store.votesWithheldUnannounced() + store.votesWithheldRepeated());
  }
}
