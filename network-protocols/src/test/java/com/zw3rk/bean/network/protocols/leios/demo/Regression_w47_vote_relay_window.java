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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * rc-2026w47 vote storm (ouroboros-consensus #2534, {@code 6cc1929e7}): upstream's vote state kept
 * the 128 most recently first-seen points, and evicting a point forgot its votes, so a later copy
 * was verified, counted and RELAYED again; with more points in circulation than the bound, every
 * node re-accepted and re-relayed the same votes without end. The fix takes a vote only while its
 * point is among the newest {@link LeiosVotable#LEIOS_VOTE_WINDOW} blocks of the current chain,
 * checked before anything else.
 *
 * <p>Bean had the same shape one hop earlier: {@link LeiosVoteDedupGate} is a bounded
 * insertion-ordered seen-set (8192 keys live), and a vote it has evicted is admitted again and
 * handed to {@link LeiosRelayStore#putVotes}, which re-published it to every downstream subscriber.
 * With the gate disabled (offer intake off) nothing deduped at all, and no path looked at whether
 * the point was still worth a vote. These regressions pin the relay half of the fix: a peer's vote
 * goes downstream only while its point is votable, and only once while it is; the local observer
 * (the tally) still sees every deposit, because rc-2026w46 counts votes for any point.
 */
final class Regression_w47_vote_relay_window {

  private static byte[] point(int i) {
    byte[] b = new byte[32];
    b[0] = (byte) 0xAB;
    b[28] = (byte) (i >>> 24);
    b[29] = (byte) (i >>> 16);
    b[30] = (byte) (i >>> 8);
    b[31] = (byte) i;
    return b;
  }

  private static DemoLeiosNotify.Vote vote(int point, int seat) {
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80; // the compression flag a real signature carries
    sig[44] = (byte) (point >>> 8);
    sig[45] = (byte) point;
    sig[46] = (byte) (seat >>> 8);
    sig[47] = (byte) seat;
    return new DemoLeiosNotify.Vote(point(point), seat, sig);
  }

  /** A point no test ever drops from its window: ends a drain deterministically. */
  private static final int SENTINEL_POINT = 0x7FFF_FFFF;

  /** Points in a mutable window; the sentinel is always votable. */
  private static final class Window implements LeiosVotable {
    private final Set<java.nio.ByteBuffer> points = ConcurrentHashMap.newKeySet();

    Window(int... initial) {
      add(SENTINEL_POINT);
      for (int p : initial) {
        add(p);
      }
    }

    void add(int p) {
      points.add(java.nio.ByteBuffer.wrap(point(p)));
    }

    void remove(int p) {
      points.remove(java.nio.ByteBuffer.wrap(point(p)));
    }

    @Override
    public boolean votable(byte[] rbHash) {
      return points.contains(java.nio.ByteBuffer.wrap(rbHash));
    }
  }

  /**
   * Everything {@code sub} has been served so far: publish a sentinel vote, then read until it
   * comes out (a store-order log, so everything published before it is ahead of it).
   */
  private static List<DemoLeiosNotify.Vote> drain(
      LeiosRelayStore store, DemoLeiosNotifyServer.Source sub, int sentinelSeat)
      throws InterruptedException {
    DemoLeiosNotify.Vote sentinel = vote(SENTINEL_POINT, sentinelSeat);
    store.putVotes(List.of(sentinel));
    List<DemoLeiosNotify.Vote> served = new ArrayList<>();
    while (true) {
      DemoLeiosNotify n = sub.next();
      if (n instanceof DemoLeiosNotify.Votes vs) {
        for (DemoLeiosNotify.Vote v : vs.votes()) {
          if (v.equals(sentinel)) {
            return served;
          }
          served.add(v);
        }
      }
    }
  }

  private static int count(List<DemoLeiosNotify.Vote> votes, DemoLeiosNotify.Vote v) {
    return Collections.frequency(votes, v);
  }

  /** Deposit through the gate, as {@code LeiosEbFollower}/{@code LeiosOfferIntake} do. */
  private static void deposit(
      LeiosVoteDedupGate gate, LeiosRelayStore store, List<DemoLeiosNotify.Vote> batch) {
    List<DemoLeiosNotify.Vote> admitted = gate.admit(batch);
    if (admitted == batch || !admitted.isEmpty()) {
      store.putVotes(admitted);
    }
  }

  @Test
  @Timeout(30)
  void aVoteTheGateEvictedAndReadmitsIsNotRelayedAgain() throws InterruptedException {
    LeiosRelayStore store = new LeiosRelayStore();
    store.setVotable(new Window(0));
    List<DemoLeiosNotify.Vote> observed = new CopyOnWriteArrayList<>();
    store.setVoteObserver(observed::addAll);
    DemoLeiosNotifyServer.Source sub = store.notificationSource();
    LeiosVoteDedupGate gate = new LeiosVoteDedupGate(4);

    DemoLeiosNotify.Vote a = vote(0, 0);
    deposit(gate, store, List.of(a));
    for (int seat = 1; seat <= 4; seat++) {
      deposit(gate, store, List.of(vote(0, seat))); // four newer keys: the gate forgets `a`
    }
    // The bug's first half, unchanged by the fix: the bounded gate admits the evicted vote again.
    assertEquals(List.of(a), gate.admit(List.of(a)), "the gate re-admits an evicted vote");
    store.putVotes(List.of(a));

    List<DemoLeiosNotify.Vote> served = drain(store, sub, 0);
    assertEquals(1, count(served, a), "relayed once, not once per admission: " + served.size());
    assertEquals(2, count(observed, a), "the tally still sees both deposits (it dedups by seat)");
    assertEquals(1, store.votesRelayDuplicates(), "the repeat is counted");
  }

  @Test
  @Timeout(30)
  void aVoteForAPointOutsideTheWindowIsNotRelayedButIsObserved() throws InterruptedException {
    LeiosRelayStore store = new LeiosRelayStore();
    store.setVotable(new Window(1));
    List<DemoLeiosNotify.Vote> observed = new CopyOnWriteArrayList<>();
    store.setVoteObserver(observed::addAll);
    DemoLeiosNotifyServer.Source sub = store.notificationSource();

    DemoLeiosNotify.Vote old = vote(0, 0);
    DemoLeiosNotify.Vote live = vote(1, 0);
    store.putVotes(List.of(old, live));
    store.putVotes(List.of(old)); // an all-non-votable batch

    List<DemoLeiosNotify.Vote> served = drain(store, sub, 0);
    assertEquals(List.of(live), served, "only the votable vote goes downstream");
    assertEquals(2, count(observed, old), "the tally sees the non-votable vote (w46 counts it)");
    assertEquals(1, count(observed, live));
    assertEquals(2, store.votesNotVotable(), "each non-votable vote is counted");
  }

  @Test
  @Timeout(30)
  void aPointThatLeavesTheWindowStopsRelayingAndComesBackOnlyWhileVotable()
      throws InterruptedException {
    LeiosRelayStore store = new LeiosRelayStore();
    Window window = new Window(0);
    store.setVotable(window);
    DemoLeiosNotifyServer.Source sub = store.notificationSource();
    DemoLeiosNotify.Vote a = vote(0, 0);
    DemoLeiosNotify.Vote b = vote(0, 1);

    store.putVotes(List.of(a));
    window.remove(0); // eight newer blocks were adopted on top of point 0
    for (int p = 1; p <= 2 * LeiosVotable.LEIOS_VOTE_WINDOW; p++) {
      window.add(p);
      store.putVotes(List.of(vote(p, 0))); // new points: the store may prune point 0 now
    }
    store.putVotes(List.of(a, b));

    List<DemoLeiosNotify.Vote> served = drain(store, sub, 0);
    assertEquals(1, count(served, a), "a was relayed while votable, and not after");
    assertEquals(0, count(served, b), "b arrived after its point left the window");
    assertEquals(2, store.votesNotVotable());
  }

  /**
   * Upstream's {@code prop_replayTakesEachVoteOnce} shape: twice the upstream point bound plus a
   * window's worth of points, one vote each, arriving three times in fresh orders through a gate
   * far smaller than the circulation. Each votable vote goes downstream exactly once, no other
   * vote goes at all.
   */
  @Test
  @Timeout(60)
  void aReplayStormRelaysEachVotableVoteOnceAndNothingElse() throws InterruptedException {
    int points = 2 * 128 + LeiosVotable.LEIOS_VOTE_WINDOW;
    Random random = new Random(0x2534);
    List<Integer> all = new ArrayList<>();
    for (int i = 0; i < points; i++) {
      all.add(i);
    }
    List<Integer> shuffled = new ArrayList<>(all);
    Collections.shuffle(shuffled, random);
    Set<Integer> votable = new HashSet<>(shuffled.subList(0, LeiosVotable.LEIOS_VOTE_WINDOW));
    Window window = new Window();
    votable.forEach(window::add);

    LeiosRelayStore store = new LeiosRelayStore();
    store.setVotable(window);
    DemoLeiosNotifyServer.Source sub = store.notificationSource();
    LeiosVoteDedupGate gate = new LeiosVoteDedupGate(64);
    for (int round = 0; round < 3; round++) {
      Collections.shuffle(all, random);
      for (int i : all) {
        deposit(gate, store, List.of(vote(i, 0)));
      }
    }

    List<DemoLeiosNotify.Vote> served = drain(store, sub, 1);
    for (int i = 0; i < points; i++) {
      int expected = votable.contains(i) ? 1 : 0;
      assertEquals(expected, count(served, vote(i, 0)), "point " + i + " votable=" + votable);
    }
    assertEquals(LeiosVotable.LEIOS_VOTE_WINDOW, served.size());
    assertTrue(store.votesNotVotable() >= 2L * (points - LeiosVotable.LEIOS_VOTE_WINDOW));
  }

  @Test
  @Timeout(30)
  void withoutAWindowTheStoreRelaysEveryDepositAsBefore() throws InterruptedException {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosNotifyServer.Source sub = store.notificationSource();
    DemoLeiosNotify.Vote a = vote(0, 0);
    store.putVotes(List.of(a));
    store.putVotes(List.of(a));

    assertEquals(2, count(drain(store, sub, 0), a), "no predicate installed: pass-through");
    assertEquals(0, store.votesNotVotable());
  }

  @Test
  @Timeout(30)
  void aSignatureWithoutTheCompressionFlagIsNotRelayed() throws InterruptedException {
    // rc-2026w47's decoder refuses it (and a w46 peer's full unpack does), disconnecting bean.
    LeiosRelayStore store = new LeiosRelayStore();
    store.setVotable(new Window(0));
    List<DemoLeiosNotify.Vote> observed = new CopyOnWriteArrayList<>();
    store.setVoteObserver(observed::addAll);
    DemoLeiosNotifyServer.Source sub = store.notificationSource();
    byte[] flagClear = vote(0, 0).signature().clone();
    flagClear[0] = 0x00;
    DemoLeiosNotify.Vote bad = new DemoLeiosNotify.Vote(point(0), 0, flagClear);
    DemoLeiosNotify.Vote good = vote(0, 1);
    store.putVotes(List.of(bad, good));

    assertEquals(List.of(good), drain(store, sub, 0));
    assertEquals(1, store.votesRelayMalformed());
    assertEquals(
        List.of(bad, good, vote(SENTINEL_POINT, 0)),
        observed,
        "the tally still sees it (and rejects it there); the drain's sentinel last");
  }

  @Test
  @Timeout(30)
  void aStalledSubscriberIsStillDroppedBehindBatchesNothingWasRelayedFrom() {
    // A delivery-only node keeps its batch reachable through the observer delivery, so it must
    // weigh that batch: a subscriber that stops reading during a storm of non-votable votes is
    // released at the lag bound, exactly as it was when those batches were relayed.
    LeiosRelayStore store =
        new LeiosRelayStore(System::currentTimeMillis, LeiosRelayStore.MAX_RETAINED_EB_BYTES, 16);
    store.setVotable(new Window());
    DemoLeiosNotifyServer.Source stalled = store.notificationSource();
    assertEquals(1, store.subscriptionsOpen());
    List<DemoLeiosNotify.Vote> batch = new ArrayList<>();
    for (int seat = 0; seat < 20; seat++) {
      batch.add(vote(0, seat)); // point 0 is not votable: nothing relayed
    }
    store.putVotes(batch);
    assertEquals(0, store.subscriptionsOpen(), "dropped for lag: " + stalled);
  }

  @Test
  @Timeout(30)
  void aW41SubscriberSkipsBatchesNothingWasRelayedFrom() throws InterruptedException {
    LeiosRelayStore store = new LeiosRelayStore();
    store.setVotable(new Window(1));
    DemoLeiosNotifyServer.Source sub = store.notificationSource(WireGeneration.W41);
    store.putVotes(List.of(vote(0, 0)));
    store.putVotes(List.of(vote(0, 1)));
    DemoLeiosNotify.Vote live = vote(1, 0);
    store.putVotes(List.of(live));

    assertEquals(List.of(live), drain(store, sub, 0));
  }

  @Test
  void aFullPointRefusesNewVotesInsteadOfEvictingRelayedOnes() {
    LeiosVoteRelayFilter filter = new LeiosVoteRelayFilter(rb -> true);
    for (int seat = 0; seat < LeiosVoteRelayFilter.MAX_SEATS_PER_POINT; seat++) {
      assertEquals(1, filter.relayable(List.of(vote(0, seat))).size());
    }
    assertTrue(filter.relayable(List.of(vote(0, 65_000))).isEmpty(), "full: not relayed");
    assertTrue(filter.relayable(List.of(vote(0, 0))).isEmpty(), "and the first is still held");
    assertEquals(1, filter.full());
    assertEquals(1, filter.duplicates());
  }

  @Test
  void pointsAreEvictedOnlyPastTheBoundWhenThePredicateKeepsThemAllVotable() {
    LeiosVoteRelayFilter filter = new LeiosVoteRelayFilter(rb -> true);
    for (int p = 0; p < LeiosVoteRelayFilter.MAX_POINTS; p++) {
      filter.relayable(List.of(vote(p, 0)));
    }
    assertEquals(0, filter.pointsEvicted());
    filter.relayable(List.of(vote(LeiosVoteRelayFilter.MAX_POINTS, 0)));
    assertEquals(1, filter.pointsEvicted());
    assertEquals(LeiosVoteRelayFilter.MAX_POINTS, filter.heldPoints());
  }

  @Test
  @Timeout(30)
  void aVoteWhoseSignatureIsNotAPointIsNotRelayedAndEndsTheSession() throws InterruptedException {
    // The point check stands in for blst here; node-app's production regression runs the real one.
    // Round 4 (owner, 2026-11-22): an in-window non-point ends the peer's session, as rc-2026w47
    // disconnects on MalformedSignature; the votes after it in the message are not taken.
    byte[] notAPoint = vote(1, 1).signature();
    LeiosRelayStore store = new LeiosRelayStore();
    store.setVotable(new Window(1), sig -> !java.util.Arrays.equals(sig, notAPoint));
    List<DemoLeiosNotify.Vote> observed = new CopyOnWriteArrayList<>();
    store.setVoteObserver(observed::addAll);
    DemoLeiosNotifyServer.Source sub = store.notificationSource();
    DemoLeiosNotify.Vote bad = vote(1, 1);
    DemoLeiosNotify.Vote good = vote(1, 2);
    assertThrows(LeiosVoteMalformedException.class, () -> store.putVotes(List.of(bad, good)));
    assertEquals(List.of(), observed, "nothing before the malformed vote, nothing after it");

    assertEquals(List.of(), drain(store, sub, 0), "nothing was relayed");
    assertEquals(1, store.votesRelayMalformed());
    assertThrows(LeiosVoteMalformedException.class, () -> store.putVotes(List.of(bad)));
    assertEquals(2, store.votesRelayMalformed(), "never recorded: a repeat ends the session again");
  }

  @Test
  void thePointCheckRunsOnlyForAVoteThatWouldOtherwiseBeRelayed() {
    // Upstream's order: window, then seen, then validation (which unpacks the point, #2536).
    java.util.concurrent.atomic.AtomicInteger checks =
        new java.util.concurrent.atomic.AtomicInteger();
    LeiosVoteRelayFilter filter =
        new LeiosVoteRelayFilter(
            new Window(0),
            sig -> {
              checks.incrementAndGet();
              return true;
            });
    DemoLeiosNotify.Vote live = vote(0, 0);
    assertEquals(List.of(live), filter.relayable(List.of(live)));
    assertEquals(1, checks.get());
    filter.relayable(List.of(live)); // a duplicate
    filter.relayable(List.of(vote(5, 0))); // not votable
    byte[] flagClear = vote(0, 1).signature().clone();
    flagClear[0] = 0;
    filter.relayable(List.of(new DemoLeiosNotify.Vote(point(0), 1, flagClear))); // not compressed
    assertEquals(1, checks.get(), "none of those paid a point check");
    assertEquals(1, filter.pointChecks());
  }

  @Test
  void aBatchHoldingTheSameNewVoteTwiceRelaysItOnce() {
    LeiosVoteRelayFilter filter = new LeiosVoteRelayFilter(new Window(0), sig -> true);
    DemoLeiosNotify.Vote a = vote(0, 0);
    assertEquals(List.of(a), filter.relayable(List.of(a, a)));
    assertEquals(1, filter.duplicates());
    assertEquals(1, filter.pointChecks(), "the in-batch repeat pays no point check");
  }
}
