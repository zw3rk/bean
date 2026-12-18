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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * BF-4 (W51 adversarial review N1 / §7 item 3; node-gym LEIOS-W51 N1 and Q2): a peer vote that
 * arrives after upstream's {@code voteUntil} is screened on the receiving thread, before the relay
 * and the tally. Before the fix bean took such a vote like an on-time one: the tally ran a BLS
 * pairing for it, counted it when valid, and a bad signature cost the sender nothing — so a peer
 * could fill the grace band with garbage, and a reconnecting peer could replay it for fresh work.
 *
 * <p>The signature check here is a stand-in (a signature whose last byte is {@code 0x66} is bad)
 * that counts its calls, so "no signature work" is observable; node-app's {@code
 * Regression_bf4_producer_late_votes} runs the real BLS check through the producer.
 */
final class Regression_bf4_late_vote_gate {

  private static final byte BAD = 0x66;
  private static final long GRACE = LeiosLateVoteGate.VOTE_LATE_GRACE_MILLIS;
  private static final long DEADLINE = 1_000_000L;

  private static byte[] rb(int n) {
    byte[] b = new byte[32];
    b[0] = (byte) 0xB4;
    b[31] = (byte) n;
    return b;
  }

  private static DemoLeiosNotify.Vote vote(int rb, int seat, byte variant) {
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80;
    sig[45] = (byte) seat;
    sig[46] = (byte) rb;
    sig[47] = variant;
    return new DemoLeiosNotify.Vote(rb(rb), seat, sig);
  }

  private static DemoLeiosNotify.Vote good(int rb, int seat) {
    return vote(rb, seat, (byte) 1);
  }

  private static DemoLeiosNotify.Vote bad(int rb, int seat) {
    return vote(rb, seat, BAD);
  }

  /** One node: its store, gate, clock, observed (tallied) votes and signature-check count. */
  private static final class Node {
    final AtomicLong now = new AtomicLong(DEADLINE);
    final AtomicInteger signatureChecks = new AtomicInteger();
    final Map<Integer, Long> deadlines = new HashMap<>();
    final List<DemoLeiosNotify.Vote> observed = new CopyOnWriteArrayList<>();
    final LeiosRelayStore store = new LeiosRelayStore();
    final LeiosLateVoteGate gate;

    Node(LeiosInvalidVoteCache cache) {
      deadlines.put(1, DEADLINE); // RB 1: voteUntil = DEADLINE
      deadlines.put(2, DEADLINE + 10 * GRACE); // RB 2: far from late
      gate =
          new LeiosLateVoteGate(
              rbHash -> {
                Long d = deadlines.get(rbHash[31] & 0xFF);
                return d == null ? LeiosLateVoteGate.UNKNOWN_DEADLINE : d;
              },
              vote -> {
                signatureChecks.incrementAndGet();
                return vote.signature()[47] == BAD
                    ? LeiosLateVoteGate.Verdict.INVALID
                    : LeiosLateVoteGate.Verdict.VALID;
              },
              cache,
              now::get);
      store.setLateVoteGate(gate);
      store.setVoteObserver(observed::addAll);
    }

    Node() {
      this(new LeiosInvalidVoteCache());
    }

    void lateBy(long millis) {
      now.set(DEADLINE + millis);
    }
  }

  /** Everything served to {@code sub} up to and including {@code end}. */
  private static List<DemoLeiosNotify.Vote> drain(
      LeiosRelayStore store, DemoLeiosNotifyServer.Source sub, DemoLeiosNotify.Vote end)
      throws InterruptedException {
    store.putVotes(List.of(end));
    List<DemoLeiosNotify.Vote> served = new ArrayList<>();
    while (!served.contains(end)) {
      if (sub.next() instanceof DemoLeiosNotify.Votes vs) {
        served.addAll(vs.votes());
      }
    }
    return served;
  }

  // ---- (+) honest on-time votes are unaffected ------------------------------------------------

  @Test
  @Timeout(30)
  void onTimeVotesPassUntouchedWithNoSignatureWork() throws Exception {
    Node node = new Node();
    DemoLeiosNotifyServer.Source sub = node.store.notificationSource();
    List<DemoLeiosNotify.Vote> batch = List.of(good(1, 0), bad(1, 1), good(2, 2));
    // At the deadline instant itself a vote is still on time (upstream: received > voteUntil).
    LeiosLateVoteGate.Screen screen = node.gate.screen(batch);
    assertSame(batch, screen.kept(), "nothing screened: the caller's own list goes on");
    assertEquals(LeiosLateVoteGate.NONE, screen.penaltyAt());

    node.store.putVotes(batch);
    DemoLeiosNotify.Vote end = good(2, 9);
    assertEquals(List.of(good(1, 0), bad(1, 1), good(2, 2), end), drain(node.store, sub, end));
    assertEquals(List.of(good(1, 0), bad(1, 1), good(2, 2), end), node.observed);
    assertEquals(0, node.signatureChecks.get(), "an on-time vote costs the gate no pairing");
    assertEquals(0, node.gate.cache().size(), "and never touches the cache");
  }

  @Test
  @Timeout(30)
  void votesForAnRbWithNoKnownDeadlineTakeThePreBf4Path() {
    Node node = new Node();
    node.lateBy(10 * GRACE);
    DemoLeiosNotify.Vote unknown = bad(7, 0); // RB 7 has no deadline here
    node.store.putVotes(List.of(unknown));
    assertEquals(List.of(unknown), node.observed);
    assertEquals(0, node.signatureChecks.get());
  }

  // ---- (-) the grace band: never counted, signature checked once, bad ones penalized ----------

  @Test
  @Timeout(30)
  void aValidGraceBandVoteIsDroppedWithoutPenaltyAndNotVerifiedTwice() throws Exception {
    Node node = new Node();
    DemoLeiosNotifyServer.Source sub = node.store.notificationSource();
    node.lateBy(1);
    DemoLeiosNotify.Vote late = good(1, 3);
    DemoLeiosNotify.Vote onTime = good(2, 4);
    node.store.putVotes(List.of(late, onTime)); // no throw: the peer is kept
    assertEquals(List.of(onTime), node.observed, "the late vote never reaches the tally");
    assertEquals(1, node.gate.lateDroppedValid());
    assertEquals(1, node.signatureChecks.get());

    // The same vote again — on this connection or any other: dropped from the cache, no pairing.
    node.store.putVotes(List.of(late));
    assertEquals(1, node.signatureChecks.get(), "the cached verdict is reused");
    assertEquals(1, node.gate.replayedLate());

    DemoLeiosNotify.Vote end = good(2, 9);
    assertEquals(List.of(onTime, end), drain(node.store, sub, end), "a late vote is not relayed");
  }

  @Test
  @Timeout(30)
  void aBadGraceBandVoteEndsTheSessionAfterTheVotesBeforeIt() throws Exception {
    Node node = new Node();
    DemoLeiosNotifyServer.Source sub = node.store.notificationSource();
    node.lateBy(GRACE); // the last instant of the grace band
    DemoLeiosNotify.Vote before = good(2, 1);
    DemoLeiosNotify.Vote lateGood = good(1, 2);
    DemoLeiosNotify.Vote lateBad = bad(1, 3);
    DemoLeiosNotify.Vote after = good(2, 4);
    LeiosVoteLateException e =
        assertThrows(
            LeiosVoteLateException.class,
            () -> node.store.putVotes(List.of(before, lateGood, lateBad, after)));
    assertEquals(LeiosLateVoteGate.Reason.LATE_INVALID_SIGNATURE, e.reason());
    assertEquals(3, e.voterId());
    assertEquals(List.of(before), node.observed, "taken before it; it and the rest are not");
    assertEquals(1, node.gate.penalizedInvalid());
    assertEquals(1, node.gate.lateDroppedValid());
    assertEquals(2, node.signatureChecks.get());
    assertEquals(
        LeiosInvalidVoteCache.Kind.INVALID_SIGNATURE,
        node.gate.cache().lookup(lateBad, node.now.get()));

    DemoLeiosNotify.Vote end = good(2, 9);
    assertEquals(List.of(before, end), drain(node.store, sub, end));
  }

  @Test
  @Timeout(30)
  void aReconnectingPeerReplayingAProvenInvalidVoteIsPenalizedWithoutReverification() {
    // Two connections share one store (and so one gate and one cache), as the standing link and
    // the offer intakes do in production.
    Node node = new Node();
    node.lateBy(5_000);
    DemoLeiosNotify.Vote lateBad = bad(1, 6);
    assertThrows(LeiosVoteLateException.class, () -> node.store.putVotes(List.of(lateBad)));
    assertEquals(1, node.signatureChecks.get());

    for (int reconnect = 0; reconnect < 50; reconnect++) {
      LeiosVoteLateException again =
          assertThrows(LeiosVoteLateException.class, () -> node.store.putVotes(List.of(lateBad)));
      assertEquals(LeiosLateVoteGate.Reason.REPLAYED_INVALID, again.reason());
    }
    assertEquals(1, node.signatureChecks.get(), "50 replays, one pairing");
    assertEquals(50, node.gate.penalizedReplayedInvalid());
    assertTrue(node.observed.isEmpty());
  }

  // ---- (-) past the grace: upstream's ExnLeiosVoteTooLate, with no signature work ------------

  @Test
  @Timeout(30)
  void aVotePastTheGraceEndsTheSessionWithNoSignatureWork() {
    Node node = new Node();
    node.lateBy(GRACE + 1);
    LeiosVoteLateException e =
        assertThrows(LeiosVoteLateException.class, () -> node.store.putVotes(List.of(good(1, 0))));
    assertEquals(LeiosLateVoteGate.Reason.PAST_GRACE, e.reason());
    assertEquals(0, node.signatureChecks.get(), "classified on the clock alone");
    assertEquals(1, node.gate.penalizedPastGrace());
    assertTrue(node.observed.isEmpty(), "no tally (ledger/forecast) work at all");
  }

  // ---- own votes, the opt-out, the property ---------------------------------------------------

  @Test
  @Timeout(30)
  void thisNodesOwnVotesAreNeverScreened() {
    Node node = new Node();
    node.lateBy(10 * GRACE);
    DemoLeiosNotify.Vote own = good(1, 0);
    node.store.putVotes(List.of(own), Runnable::run);
    assertEquals(List.of(own), node.observed);
    assertEquals(0, node.gate.penalizedPastGrace());
  }

  @Test
  @Timeout(30)
  void withoutTheGateALateVoteIsTakenAsBefore() {
    Node node = new Node();
    node.store.setLateVoteGate(null); // -Dcardano.bean.leios.vote.lateGate=off installs nothing
    node.lateBy(10 * GRACE);
    DemoLeiosNotify.Vote late = bad(1, 0);
    node.store.putVotes(List.of(late));
    assertEquals(List.of(late), node.observed);
  }

  @Test
  void theGateIsOnUnlessSwitchedOff() {
    assertTrue(LeiosLateVoteGate.enabled(null), "default ON");
    assertTrue(LeiosLateVoteGate.enabled(""));
    assertTrue(LeiosLateVoteGate.enabled("on"));
    assertFalse(LeiosLateVoteGate.enabled("off"));
    assertFalse(LeiosLateVoteGate.enabled(" OFF "));
    assertFalse(LeiosLateVoteGate.enabled("false"));
  }

  @Test
  void theMetricsNameEveryReason() {
    Node node = new Node();
    String text = node.gate.prometheus();
    for (LeiosLateVoteGate.Reason r : LeiosLateVoteGate.Reason.values()) {
      assertTrue(
          text.contains("bean_leios_late_votes_penalized_total{reason=\"" + r.label() + "\"} 0"),
          r.label());
    }
    assertTrue(text.contains("bean_leios_late_votes_dropped_total{reason=\"valid\"} 0"));
    assertTrue(text.contains("bean_leios_late_vote_signature_checks_total 0"));
    assertTrue(text.contains("bean_leios_invalid_vote_cache_entries 0"));
  }

  // ---- the cache is bounded by size and by time ----------------------------------------------

  @Test
  void theCacheEvictsTheOldestPastItsCapacity() {
    LeiosInvalidVoteCache cache = new LeiosInvalidVoteCache(4, 60_000);
    for (int seat = 0; seat < 10; seat++) {
      cache.record(bad(1, seat), LeiosInvalidVoteCache.Kind.INVALID_SIGNATURE, 0);
    }
    assertEquals(4, cache.size());
    assertEquals(6, cache.evicted());
    assertNull(cache.lookup(bad(1, 0), 1), "the oldest went first");
    assertEquals(LeiosInvalidVoteCache.Kind.INVALID_SIGNATURE, cache.lookup(bad(1, 9), 1));
    // The key is the whole vote: another signature of a cached seat is not cached.
    assertNull(cache.lookup(good(1, 9), 1));
  }

  @Test
  void theCacheForgetsAVerdictAfterItsTtl() {
    LeiosInvalidVoteCache cache = new LeiosInvalidVoteCache(16, 1_000);
    cache.record(bad(1, 0), LeiosInvalidVoteCache.Kind.INVALID_SIGNATURE, 0);
    cache.record(good(1, 1), LeiosInvalidVoteCache.Kind.LATE, 500);
    assertEquals(LeiosInvalidVoteCache.Kind.INVALID_SIGNATURE, cache.lookup(bad(1, 0), 999));
    assertNull(cache.lookup(bad(1, 0), 1_000), "expired");
    cache.record(good(1, 2), LeiosInvalidVoteCache.Kind.LATE, 1_600); // sweeps the expired head
    assertEquals(1, cache.size());
    assertEquals(2, cache.expired());
  }

  @Test
  @Timeout(30)
  void anExpiredVerdictIsJudgedAgainNotTrustedForever() {
    LeiosInvalidVoteCache cache = new LeiosInvalidVoteCache(16, 1_000);
    Node node = new Node(cache);
    node.lateBy(100);
    DemoLeiosNotify.Vote lateBad = bad(1, 0);
    assertThrows(LeiosVoteLateException.class, () -> node.store.putVotes(List.of(lateBad)));
    node.lateBy(1_200); // the verdict expired, the vote is still in the grace band
    LeiosVoteLateException e =
        assertThrows(LeiosVoteLateException.class, () -> node.store.putVotes(List.of(lateBad)));
    assertEquals(LeiosLateVoteGate.Reason.LATE_INVALID_SIGNATURE, e.reason());
    assertEquals(2, node.signatureChecks.get());
  }
}
