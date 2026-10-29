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

import static com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyLoopback.HEX;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * A forged EB's announcement, body offer and closure offer reach a W42 subscriber within a bound
 * even when a backlog of vote batches sits ahead of them in the log.
 *
 * <p>Live (darwin-2 to the Fly relay, 2026-10-29): the producer held the body and closure of its
 * own EB 11 ms after the forge, yet the relay saw the first offer 0.6 to 3.3 s after the
 * announcement. The notify consumer takes ONE message per round trip (~130-180 ms), and the log is
 * a single FIFO, so every vote batch appended before the announcement cost a round trip first. The
 * clock below is simulated: each {@code next()} is one consumer round trip of {@link #RTT_MS}.
 */
final class LeiosRelayStoreEbClassPriorityTest {

  private static final long SLOT = 1_126_429L;
  private static final long RTT_MS = 150;
  /** The bound: the three EB-class messages inside four round trips. */
  private static final long BOUND_MS = 4 * RTT_MS;

  private static final DemoPoint POINT =
      new DemoPoint(
          SLOT,
          HEX.parseHex("659c6a286cffe25ad0a187ee606f413a2fd912e2815488315009b4a34d556ce0"));

  private static final DemoLeiosFetch.Block EB =
      new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(filled(32, 0xA1), 100)));

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static DemoLeiosNotify.BlockAnnouncement announcement() throws IOException {
    try (InputStream in =
        LeiosRelayStoreEbClassPriorityTest.class.getResourceAsStream(
            "/leios/notify-w32-announcement-rb51942.cbor")) {
      return assertInstanceOf(
          DemoLeiosNotify.BlockAnnouncement.class, DemoLeiosNotify.decode(in.readAllBytes()));
    }
  }

  private static List<DemoLeiosNotify.Vote> oneVote(int seed) {
    return List.of(new DemoLeiosNotify.Vote(filled(32, seed), seed, filled(48, seed + 1)));
  }

  /** The forge's order: body and closure deposited, then the announcement. */
  private static void forgeOwnEb(LeiosRelayStore store) throws IOException {
    store.putEb(POINT, EB);
    store.putTxs(POINT, List.of(new byte[100]));
    assertTrue(store.putAnnouncement(announcement()));
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) announcement, body offer, closure offer within the bound behind 60 votes")
  void ebClassMessagesOvertakeTheVoteBacklog() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W42);
    for (int i = 0; i < 60; i++) {
      store.putVotes(oneVote(i + 1)); // other pools' votes, appended before our forge
    }
    forgeOwnEb(store);

    long simulatedMs = 0;
    List<DemoLeiosNotify> firstThree = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      firstThree.add(sub.next());
      simulatedMs += RTT_MS; // one RequestNext/reply per message
    }

    assertInstanceOf(DemoLeiosNotify.BlockAnnouncement.class, firstThree.get(0));
    assertEquals(
        DemoLeiosNotify.BlockOffer.class, firstThree.get(1).getClass(), "the body offer second");
    assertEquals(new DemoLeiosNotify.BlockTxsOffer(POINT), firstThree.get(2));
    assertTrue(
        simulatedMs <= BOUND_MS,
        "EB-class messages took " + simulatedMs + " ms of simulated round trips");
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) no vote is lost or reordered: all 60 follow the EB-class messages, in order")
  void votesAreDeferredNotDropped() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W42);
    for (int i = 0; i < 60; i++) {
      store.putVotes(oneVote(i + 1));
    }
    forgeOwnEb(store);
    for (int i = 0; i < 3; i++) {
      sub.next(); // announcement, body offer, closure offer
    }
    for (int i = 0; i < 60; i++) {
      DemoLeiosNotify.Votes batch = assertInstanceOf(DemoLeiosNotify.Votes.class, sub.next());
      assertEquals(i + 1, batch.votes().get(0).voterId(), "vote batch " + i + " out of order");
    }
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) W36 keeps the single FIFO: votes appended first are sent first")
  void w36KeepsLogOrder() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W36);
    store.putVotes(oneVote(1));
    store.putEb(POINT, EB);
    assertInstanceOf(DemoLeiosNotify.Votes.class, sub.next());
    assertInstanceOf(DemoLeiosNotify.BlockOffer.class, sub.next());
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) an offer is still never sent before its announcement")
  void offerWaitsForItsAnnouncement() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W42);
    store.putEb(POINT, EB);
    store.putVotes(oneVote(7));
    // The offer is in the log but unannounced on this connection: only the vote goes out.
    assertInstanceOf(DemoLeiosNotify.Votes.class, sub.next());
    store.putTxs(POINT, List.of(new byte[100]));
    assertTrue(store.putAnnouncement(announcement()));
    assertInstanceOf(DemoLeiosNotify.BlockAnnouncement.class, sub.next());
    assertInstanceOf(DemoLeiosNotify.BlockOffer.class, sub.next());
    assertEquals(new DemoLeiosNotify.BlockTxsOffer(POINT), sub.next());
  }

  /** An announcement of a distinct EB at the fixture header's slot (same header, new EB hash). */
  private static DemoLeiosNotify.BlockAnnouncement announcementOf(int n) throws IOException {
    DemoLeiosNotify.BlockAnnouncement base = announcement();
    byte[] hash = filled(32, n);
    return new DemoLeiosNotify.BlockAnnouncement(
        new DemoLeiosNotify.Announcement(hash, base.announcement().ebSize()), base.rbHeader());
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) catching-up relay: a vote batch gets through after every 4 EB-class messages")
  void votesAreNotStarvedByAnEbBurst() throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W42);
    for (int i = 0; i < 10; i++) {
      store.putVotes(oneVote(i + 1));
    }
    for (int n = 1; n <= 6; n++) { // six announced EBs, each with body and closure: 18 messages
      DemoPoint p = new DemoPoint(SLOT, filled(32, n));
      store.putEb(p, EB);
      store.putTxs(p, List.of(new byte[100]));
      assertTrue(store.putAnnouncement(announcementOf(n)));
    }
    int run = 0;
    int longest = 0;
    int votes = 0;
    for (int i = 0; i < 28; i++) {
      if (sub.next() instanceof DemoLeiosNotify.Votes) {
        votes++;
        run = 0;
      } else {
        longest = Math.max(longest, ++run);
      }
    }
    assertEquals(10, votes, "every vote batch is delivered");
    assertTrue(longest <= LeiosRelayStore.MAX_EB_RUN, "longest EB-class run was " + longest);
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) deferred vote batches count toward lag: the appender drops the subscriber")
  void deferredVotesCountTowardLag() throws Exception {
    LeiosRelayStore store =
        new LeiosRelayStore(() -> 0L, LeiosRelayStore.MAX_RETAINED_EB_BYTES, 5);
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W42);
    for (int i = 0; i < 3; i++) {
      store.putVotes(oneVote(i + 1));
    }
    assertTrue(store.putAnnouncement(announcement())); // no body: nothing held to offer
    assertInstanceOf(DemoLeiosNotify.BlockAnnouncement.class, sub.next()); // defers the 3 votes
    for (int i = 0; i < 3; i++) {
      store.putVotes(oneVote(10 + i)); // 3 deferred + 3 new > 5 unconsumed
    }
    assertThrows(DemoLeiosNotifyServer.SubscriptionDroppedException.class, sub::next);
  }

  @Test
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(-) a subscriber dropped before the next scan throws and sends nothing")
  void droppedSubscriberSendsNothing() throws Exception {
    LeiosRelayStore store =
        new LeiosRelayStore(() -> 0L, LeiosRelayStore.MAX_RETAINED_EB_BYTES, 2);
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W42);
    for (int i = 0; i < 4; i++) {
      store.putVotes(oneVote(i + 1)); // exceeds 2 unconsumed: dropped by the appender
    }
    assertThrows(DemoLeiosNotifyServer.SubscriptionDroppedException.class, sub::next);
  }
}
