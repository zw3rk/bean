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

import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A W49 subscription answers each request with up to {@link DemoLeiosNotify#MAX_VOTES_W49} votes,
 * this node's own first.
 *
 * <p>Regression (magic-164, 2026-12-09, darwin-2 serve trace): every vote batch held one vote and
 * the relay kept ~8 requests outstanding, so a link moved ~8 votes per round trip. At the vote
 * deadline ~50 forwarded votes were queued ahead of our 20, which reached the relays 52-104 ms
 * (p50) after the cast, about when quorum forms; others' certificates held ~35 % of our seats.
 */
final class LeiosRelayStoreVoteMergeTest {

  private static DemoLeiosNotify.BlockAnnouncement announcement() throws IOException {
    try (InputStream in =
        LeiosRelayStoreVoteMergeTest.class.getResourceAsStream(
            "/leios/notify-w32-announcement-rb51942.cbor")) {
      return assertInstanceOf(
          DemoLeiosNotify.BlockAnnouncement.class, DemoLeiosNotify.decode(in.readAllBytes()));
    }
  }

  private static byte[] rbHashOf(DemoLeiosNotify.BlockAnnouncement a) {
    return BlockHeader.decode(a.rbHeader()).headerHash();
  }

  private static DemoLeiosNotify.Vote vote(byte[] rbHash, int seat) {
    byte[] sig = new byte[48];
    Arrays.fill(sig, (byte) (seat + 1));
    return new DemoLeiosNotify.Vote(rbHash, seat, sig);
  }

  /** Cast as the producer does: publish under no lock here, then drain if elected. */
  private static void castOwn(LeiosRelayStore store, DemoLeiosNotify.Vote vote) {
    if (store.publishOwnVotes(List.of(vote), null)) {
      store.drainRemainder();
    }
  }

  private static List<Integer> seats(DemoLeiosNotify message) {
    List<Integer> out = new ArrayList<>();
    for (DemoLeiosNotify.Vote v : assertInstanceOf(DemoLeiosNotify.Votes.class, message).votes()) {
      out.add(v.voterId());
    }
    return out;
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) W49: own votes go out first, 16 votes per message, forwarded order kept")
  void ownVotesFirstInFullMessages() throws Exception {
    DemoLeiosNotify.BlockAnnouncement a = announcement();
    byte[] rb = rbHashOf(a);
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W49);
    store.putAnnouncement(a);
    for (int seat = 0; seat < 40; seat++) {
      store.putVotes(List.of(vote(rb, seat))); // other pools' votes, forwarded one by one
    }
    for (int seat = 100; seat < 104; seat++) {
      castOwn(store, vote(rb, seat)); // ours, cast a few ms later
    }

    assertEquals(a, sub.next(), "the announcement first");
    List<Integer> first = seats(sub.next());
    assertEquals(List.of(100, 101, 102, 103, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11), first);
    List<Integer> rest = new ArrayList<>(seats(sub.next()));
    assertEquals(DemoLeiosNotify.MAX_VOTES_W49, rest.size(), "the second message is full too");
    rest.addAll(seats(sub.next()));
    List<Integer> expected = new ArrayList<>();
    for (int seat = 12; seat < 40; seat++) {
      expected.add(seat);
    }
    assertEquals(expected, rest, "every forwarded vote once, oldest first");
    assertEquals(0, store.votesWithheldRepeated() + store.votesWithheldUnannounced());
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) W49: forwarded votes never fill a message ahead of a remaining own vote")
  void forwardedVotesWaitBehindEveryOwnVote() throws Exception {
    DemoLeiosNotify.BlockAnnouncement a = announcement();
    byte[] rb = rbHashOf(a);
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W49);
    store.putAnnouncement(a);
    store.putVotes(List.of(vote(rb, 0)));
    for (int seat = 100; seat < 120; seat++) {
      castOwn(store, vote(rb, seat)); // 20 own votes: more than one message holds
    }

    assertEquals(a, sub.next());
    List<Integer> first = seats(sub.next());
    List<Integer> second = seats(sub.next());
    assertEquals(DemoLeiosNotify.MAX_VOTES_W49, first.size());
    assertTrue(first.stream().allMatch(s -> s >= 100), "the first message is all ours: " + first);
    assertEquals(List.of(116, 117, 118, 119, 0), second, "the rest of ours, then the forwarded");
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) W49: a batch is never split, so no message exceeds the cap")
  void batchesStayWholeUnderTheCap() throws Exception {
    DemoLeiosNotify.BlockAnnouncement a = announcement();
    byte[] rb = rbHashOf(a);
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W49);
    store.putAnnouncement(a);
    for (int seat = 0; seat < 10; seat++) {
      store.putVotes(List.of(vote(rb, seat)));
    }
    List<DemoLeiosNotify.Vote> ten = new ArrayList<>();
    for (int seat = 10; seat < 20; seat++) {
      ten.add(vote(rb, seat));
    }
    store.putVotes(ten); // a peer's 10-vote batch: 10 + 10 > 16, so it waits for the next message

    assertEquals(a, sub.next());
    assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), seats(sub.next()));
    List<Integer> second = seats(sub.next());
    assertEquals(List.of(10, 11, 12, 13, 14, 15, 16, 17, 18, 19), second);
    assertTrue(second.size() <= DemoLeiosNotify.MAX_VOTES_W49);
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) W49: the per-connection discipline still cuts a repeated seat out of a message")
  void disciplineStillAppliesToMergedMessages() throws Exception {
    DemoLeiosNotify.BlockAnnouncement a = announcement();
    byte[] rb = rbHashOf(a);
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W49);
    store.putAnnouncement(a);
    castOwn(store, vote(rb, 2));
    store.putVotes(List.of(vote(rb, 2))); // the echo of our own vote, relayed back by a peer
    store.putVotes(List.of(vote(rb, 0)));

    assertEquals(a, sub.next());
    assertEquals(List.of(2, 0), seats(sub.next()), "seat 2 once, then seat 0");
    assertEquals(1, store.votesWithheldRepeated());
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(=) W49: a vote let through an EB-class run still goes alone, as before")
  void starvationPathKeepsOneBatchPerMessage() throws Exception {
    DemoLeiosNotify.BlockAnnouncement a = announcement();
    byte[] rb = rbHashOf(a);
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W49);
    store.putAnnouncement(a);
    for (int seat = 0; seat < 3; seat++) {
      store.putVotes(List.of(vote(rb, seat)));
    }
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(new byte[32], 100)));
    for (int n = 1; n <= 6; n++) { // six EBs: 18 EB-class messages, so the starvation rule fires
      byte[] ebHash = new byte[32];
      Arrays.fill(ebHash, (byte) n);
      DemoPoint p = new DemoPoint(rbHashSlot(a), ebHash);
      store.putEb(p, eb);
      store.putTxs(p, List.of(new byte[100]));
      store.putAnnouncement(
          new DemoLeiosNotify.BlockAnnouncement(
              new DemoLeiosNotify.Announcement(ebHash, a.announcement().ebSize()), a.rbHeader()));
    }

    List<Integer> voteSizes = new ArrayList<>();
    for (int i = 0; i < 1 + 18 + 3; i++) {
      if (sub.next() instanceof DemoLeiosNotify.Votes votes) {
        voteSizes.add(votes.votes().size());
      }
    }
    assertEquals(List.of(1, 1, 1), voteSizes, "votes released by the starvation rule go alone");
    assertEquals(0, store.votesWithheldUnannounced());
  }

  private static long rbHashSlot(DemoLeiosNotify.BlockAnnouncement a) {
    return BlockHeader.decode(a.rbHeader()).slot();
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(=) W42: one batch per message, in log order, as before")
  void w42IsUnchanged() throws Exception {
    byte[] rb = new byte[32];
    Arrays.fill(rb, (byte) 0x11);
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W42);
    store.putVotes(List.of(vote(rb, 0)));
    castOwn(store, vote(rb, 1));

    assertEquals(List.of(0), seats(sub.next()));
    assertEquals(List.of(1), seats(sub.next()));
  }
}
