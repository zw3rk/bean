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
 * The producer's backhaul is its only path out. A session that drops can swallow what was handed to
 * it, so a NEW session re-offers what this node originated and is still useful: its own recent
 * announcements (with the body/closure offers), and its own recent votes. Measured 2026-10-29/30:
 * 4 of 67 own EBs forged during a drop were never offered after the reconnect, and 26 of 701 RBs got
 * none of our votes, 25 of them within 3 s of a drop.
 */
final class LeiosRelayStoreBackhaulReplayTest {

  private static final long SLOT = 1_126_429L;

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
        LeiosRelayStoreBackhaulReplayTest.class.getResourceAsStream(
            "/leios/notify-w32-announcement-rb51942.cbor")) {
      return assertInstanceOf(
          DemoLeiosNotify.BlockAnnouncement.class, DemoLeiosNotify.decode(in.readAllBytes()));
    }
  }

  private static List<DemoLeiosNotify.Vote> oneVote(int seed) {
    return List.of(new DemoLeiosNotify.Vote(filled(32, seed), seed, filled(48, seed + 1)));
  }

  private static final byte[] RB_HASH = filled(32, 0x77);

  /** The store, the clock it reads (millis), and an own EB forged at clock 0. */
  private record Fixture(LeiosRelayStore store, long[] now) {}

  private static Fixture forgedEb() throws IOException {
    long[] now = {0L};
    LeiosRelayStore store = new LeiosRelayStore(() -> now[0]);
    store.putEb(POINT, EB);
    store.putTxs(POINT, List.of(new byte[100]));
    assertTrue(store.putOwnAnnouncement(announcement(), RB_HASH));
    return new Fixture(store, now);
  }

  /**
   * Everything the source yields until it has been quiet for 300 ms. Live traffic goes ahead of a
   * replay, so "up to a sentinel" no longer marks the end of one.
   */
  private static List<DemoLeiosNotify> drain(
      LeiosRelayStore store, DemoLeiosNotifyServer.Source sub) throws Exception {
    List<DemoLeiosNotify> out = java.util.Collections.synchronizedList(new ArrayList<>());
    Thread reader =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    while (true) {
                      out.add(sub.next());
                    }
                  } catch (InterruptedException | RuntimeException done) {
                    // quiet, or closed
                  }
                });
    int seen = -1;
    while (seen != out.size()) {
      seen = out.size();
      Thread.sleep(300);
    }
    reader.interrupt();
    reader.join(2_000);
    return new ArrayList<>(out);
  }

  private static long count(List<DemoLeiosNotify> messages, Class<?> type) {
    return messages.stream().filter(type::isInstance).count();
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) an EB announced while no session existed is announced and offered on the next")
  void ebForgedDuringTheOutageIsReOfferedOnTheNewSession() throws Exception {
    Fixture f = forgedEb(); // forged with no subscription open: the outage
    List<DemoLeiosNotify> sent =
        drain(f.store(), f.store().notificationSource(WireGeneration.W42, true));

    assertEquals(3, sent.size(), sent.toString());
    assertInstanceOf(DemoLeiosNotify.BlockAnnouncement.class, sent.get(0));
    assertInstanceOf(DemoLeiosNotify.BlockOffer.class, sent.get(1));
    assertEquals(new DemoLeiosNotify.BlockTxsOffer(POINT), sent.get(2));
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) without the replay flag (or on W36) a new session still announces nothing")
  void noReplayWithoutTheFlagOrOnW36() throws Exception {
    Fixture f = forgedEb();
    assertEquals(
        0,
        count(
            drain(f.store(), f.store().notificationSource(WireGeneration.W42, false)),
            DemoLeiosNotify.BlockAnnouncement.class),
        "today's behaviour: a W42 subscriber is seeded with votes only");
    assertEquals(
        0,
        count(
            drain(f.store(), f.store().notificationSource(WireGeneration.W36, true)),
            DemoLeiosNotify.BlockAnnouncement.class),
        "W36 never carries an announcement");
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) an announcement older than the 120 s horizon, or whose RB left our chain, is not replayed")
  void nothingOlderThanTheBoundOrOffChainIsReplayed() throws Exception {
    Fixture f = forgedEb();
    f.store().setReplayRbOnChain(hash -> false); // orphaned
    assertEquals(
        0,
        count(
            drain(f.store(), f.store().notificationSource(WireGeneration.W42, true)),
            DemoLeiosNotify.BlockAnnouncement.class));

    f.store().setReplayRbOnChain(hash -> Arrays.equals(hash, RB_HASH)); // on chain again
    f.now()[0] = LeiosRelayStore.OWN_ANNOUNCEMENT_REPLAY_MAX_AGE_MILLIS; // exactly at the bound
    assertEquals(
        1,
        count(
            drain(f.store(), f.store().notificationSource(WireGeneration.W42, true)),
            DemoLeiosNotify.BlockAnnouncement.class));
    f.now()[0] = LeiosRelayStore.OWN_ANNOUNCEMENT_REPLAY_MAX_AGE_MILLIS + 1; // past it
    assertEquals(
        0,
        count(
            drain(f.store(), f.store().notificationSource(WireGeneration.W42, true)),
            DemoLeiosNotify.BlockAnnouncement.class));
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) own votes cast during the outage are replayed within 30 s; (-) older ones and peers' are not")
  void ownVotesWithinTheBoundAreReplayed() throws Exception {
    long[] now = {0L};
    LeiosRelayStore store = new LeiosRelayStore(() -> now[0]);
    store.publishOwnVotes(oneVote(1), null); // t=0, 40 s old at the reconnect
    store.drainRemainder();
    now[0] = 20_000L;
    store.publishOwnVotes(oneVote(2), null); // 20 s old: own, inside 30 s, outside the 8 s seed
    store.drainRemainder();
    store.putVotes(oneVote(3)); // a PEER's batch, 20 s old: keeps the 8 s seed bound
    now[0] = 38_000L;
    store.publishOwnVotes(oneVote(4), null); // 0 s old
    store.drainRemainder();
    now[0] = 40_000L;

    List<DemoLeiosNotify> sent =
        drain(store, store.notificationSource(WireGeneration.W42, true));
    List<Integer> ids = new ArrayList<>();
    for (DemoLeiosNotify n : sent) {
      ids.add(((DemoLeiosNotify.Votes) n).votes().get(0).voterId());
    }
    // oneVote(1) is 40 s old: out. (2) own at 20 s: in. (3) peer at 20 s: out. (4) in.
    assertEquals(List.of(2, 4), ids);

    // Without the flag only the 8 s seed applies: vote 4 (2 s old) and nothing older.
    List<DemoLeiosNotify> plain =
        drain(store, store.notificationSource(WireGeneration.W42, false));
    assertEquals(1, plain.size());
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) no duplicates within one session: each batch and each EB part goes out once")
  void noDuplicatesWithinOneSession() throws Exception {
    Fixture f = forgedEb();
    f.store().publishOwnVotes(oneVote(9), null);
    f.store().drainRemainder();
    DemoLeiosNotifyServer.Source sub = f.store().notificationSource(WireGeneration.W42, true);
    // The same EB comes round again live (a second observation of the forge) and a vote is cast.
    f.store().putOwnAnnouncement(announcement(), RB_HASH);
    f.store().putEb(POINT, EB);
    f.store().putTxs(POINT, List.of(new byte[100]));
    List<DemoLeiosNotify> sent = drain(f.store(), sub);

    assertEquals(1, count(sent, DemoLeiosNotify.BlockAnnouncement.class), sent.toString());
    assertEquals(1, count(sent, DemoLeiosNotify.BlockOffer.class), sent.toString());
    assertEquals(1, count(sent, DemoLeiosNotify.BlockTxsOffer.class), sent.toString());
    assertEquals(1, count(sent, DemoLeiosNotify.Votes.class), sent.toString());
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) the replay is bounded: at most 32 vote batches, and the newest batches win")
  void replayIsBoundedAndKeepsTheNewestBatches() throws Exception {
    long[] now = {0L};
    LeiosRelayStore store = new LeiosRelayStore(() -> now[0]);
    for (int i = 1; i <= 50; i++) {
      store.publishOwnVotes(oneVote(i), null);
      store.drainRemainder();
    }
    now[0] = 1_000L;
    List<DemoLeiosNotify> sent =
        drain(store, store.notificationSource(WireGeneration.W42, true));
    assertEquals(LeiosRelayStore.MAX_REPLAY_VOTE_BATCHES, sent.size());
    assertEquals(50, ((DemoLeiosNotify.Votes) sent.get(sent.size() - 1)).votes().get(0).voterId());
  }

  @Test
  @DisplayName("(+) the horizon is the useful one, below Haskell's 300 s send bound and its 600 s drop")
  void horizonIsBelowTheHaskellBounds() {
    assertTrue(LeiosRelayStore.OWN_ANNOUNCEMENT_REPLAY_MAX_AGE_MILLIS <= 120_000L);
    assertTrue(
        LeiosRelayStore.OWN_ANNOUNCEMENT_REPLAY_MAX_AGE_MILLIS
            <= LeiosRelayStore.MAX_ANNOUNCEMENT_REPLAY_AGE_MILLIS);
    assertTrue(LeiosRelayStore.MAX_ANNOUNCEMENT_REPLAY_AGE_MILLIS < 300_000L);
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) fresh traffic goes first: a fresh announcement and vote beat 20 pending replays")
  void freshTrafficOvertakesThePendingReplay() throws Exception {
    long[] now = {0L};
    LeiosRelayStore store = new LeiosRelayStore(() -> now[0]);
    for (int i = 1; i <= 20; i++) {
      store.publishOwnVotes(oneVote(i), null); // 20 pending replay batches
      store.drainRemainder();
    }
    now[0] = 1_000L;
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W42, true);
    store.putVotes(oneVote(200)); // fresh vote
    store.putAnnouncement(announcement()); // fresh announcement
    List<DemoLeiosNotify> firstFour = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      firstFour.add(sub.next());
    }
    assertEquals(
        1, count(firstFour, DemoLeiosNotify.BlockAnnouncement.class), firstFour.toString());
    assertTrue(
        firstFour.stream()
            .anyMatch(
                n ->
                    n instanceof DemoLeiosNotify.Votes v && v.votes().get(0).voterId() == 200),
        "the fresh vote is within the first K messages: " + firstFour);
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) a replayed announcement is EB-class: ahead of a deferred live vote")
  void replayedAnnouncementRanksAsEbClass() throws Exception {
    Fixture f = forgedEb();
    DemoLeiosNotifyServer.Source sub = f.store().notificationSource(WireGeneration.W42, true);
    f.store().putVotes(oneVote(201));
    assertInstanceOf(DemoLeiosNotify.BlockAnnouncement.class, sub.next());
    assertInstanceOf(DemoLeiosNotify.BlockOffer.class, sub.next());
    assertEquals(new DemoLeiosNotify.BlockTxsOffer(POINT), sub.next());
    assertEquals(201, ((DemoLeiosNotify.Votes) sub.next()).votes().get(0).voterId());
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) steady live peer votes cannot postpone the replay")
  void steadyLiveVotesDoNotPostponeTheReplay() throws Exception {
    Fixture f = forgedEb();
    DemoLeiosNotifyServer.Source sub = f.store().notificationSource(WireGeneration.W42, true);
    List<DemoLeiosNotify> sent = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      f.store().putVotes(oneVote(100 + i)); // a fresh peer vote linked before every next()
      sent.add(sub.next());
    }
    assertEquals(1, count(sent, DemoLeiosNotify.BlockAnnouncement.class), sent.toString());
    assertEquals(1, count(sent, DemoLeiosNotify.BlockOffer.class), sent.toString());
    assertEquals(1, count(sent, DemoLeiosNotify.BlockTxsOffer.class), sent.toString());
    assertInstanceOf(DemoLeiosNotify.BlockAnnouncement.class, sent.get(0));
    assertEquals(new DemoLeiosNotify.BlockTxsOffer(POINT), sent.get(2));
  }

  @Test
  @Timeout(30)
  @DisplayName("(-) an announcement that aged out between subscribe and send is not announced")
  void ageIsCheckedAtSendTime() throws Exception {
    Fixture f = forgedEb();
    DemoLeiosNotifyServer.Source sub = f.store().notificationSource(WireGeneration.W42, true);
    f.now()[0] = LeiosRelayStore.OWN_ANNOUNCEMENT_REPLAY_MAX_AGE_MILLIS + 1;
    f.store().putVotes(oneVote(77));
    assertEquals(77, ((DemoLeiosNotify.Votes) sub.next()).votes().get(0).voterId());
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) peers' single-vote churn cannot evict our own batch from the replay")
  void peerVoteChurnDoesNotEvictOwnBatches() throws Exception {
    long[] now = {0L};
    LeiosRelayStore store = new LeiosRelayStore(() -> now[0]);
    store.publishOwnVotes(oneVote(1), null);
    store.drainRemainder();
    for (int i = 0; i < 100; i++) {
      store.putVotes(oneVote(100 + i)); // a vote window's worth of one-vote peer batches
    }
    now[0] = 2_000L;
    List<DemoLeiosNotify> sent =
        drain(store, store.notificationSource(WireGeneration.W42, true));
    assertTrue(
        sent.stream()
            .anyMatch(
                n -> n instanceof DemoLeiosNotify.Votes v && v.votes().get(0).voterId() == 1),
        "our own batch is still replayed");
  }
}
