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

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Count first (no behaviour change): the peer votes {@link LeiosRelayStore} relays that an
 * rc-2026w49 receiver (ouroboros-consensus {@code a65b396b}) disconnects on — a signature the tally
 * later disproves ({@code ExnLeiosInvalidVote}), and a vote relayed more than 2 s before {@code
 * voteFrom = onset + 3·L_hdr} ({@code ExnLeiosVoteTooEarly}) or more than 60 s after {@code
 * voteUntil} ({@code ExnLeiosVoteTooLate}). Each test also checks that what is relayed is unchanged
 * by the counting.
 */
final class Regression_w49_relay_disconnect_counts {

  /** Votable: points 0..7. */
  private static boolean votable(byte[] rb) {
    return rb[0] == (byte) 0xAC && (rb[31] & 0xFF) < 8;
  }

  private static byte[] point(int i) {
    byte[] b = new byte[32];
    b[0] = (byte) 0xAC;
    b[31] = (byte) i;
    return b;
  }

  private static DemoLeiosNotify.Vote vote(int point, int seat, int variant) {
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80;
    sig[44] = (byte) point;
    sig[45] = (byte) seat;
    sig[47] = (byte) variant;
    return new DemoLeiosNotify.Vote(point(point), seat, sig);
  }

  private static LeiosRelayStore store(AtomicLong clock) {
    LeiosRelayStore store = new LeiosRelayStore(clock::get);
    store.setVotable(Regression_w49_relay_disconnect_counts::votable, sig -> true);
    return store;
  }

  // ---- relayed, then disproven ------------------------------------------------------------------

  @Test
  void onlyARelayedVoteTheTallyDisprovesIsCountedAndOnlyOnce() {
    LeiosRelayStore store = store(new AtomicLong());
    DemoLeiosNotify.Vote relayed = vote(0, 5, 1);
    DemoLeiosNotify.Vote refused = vote(0, 5, 2); // the seat is taken: never relayed
    DemoLeiosNotify.Vote outside = vote(100, 6, 1); // not votable: never relayed
    store.putVotes(List.of(relayed));
    store.putVotes(List.of(refused));
    store.putVotes(List.of(outside));

    store.voteProvenInvalid(point(0), 5, refused.signature());
    store.voteProvenInvalid(point(100), 6, outside.signature());
    store.voteProvenInvalid(point(0), 7, vote(0, 7, 1).signature()); // a seat never relayed
    assertEquals(0, store.votesRelayDisproven(), "no vote that went downstream was disproven");

    store.voteProvenInvalid(point(0), 5, relayed.signature());
    assertEquals(1, store.votesRelayDisproven());
    store.voteProvenInvalid(point(0), 5, relayed.signature());
    assertEquals(1, store.votesRelayDisproven(), "a second verdict on the same vote is one vote");
    assertEquals(0, store.votesRelayReopened(), "reopened needs a second vote; this counter not");
  }

  @Test
  void theSecondVoteAReopenedSeatRelaysIsCountedWhenItIsDisprovenToo() {
    LeiosRelayStore store = store(new AtomicLong());
    DemoLeiosNotify.Vote first = vote(1, 9, 1);
    DemoLeiosNotify.Vote second = vote(1, 9, 2);
    store.putVotes(List.of(first));
    store.voteProvenInvalid(point(1), 9, first.signature());
    store.putVotes(List.of(second));
    assertEquals(1, store.votesRelayReopened());
    store.voteProvenInvalid(point(1), 9, second.signature());
    assertEquals(2, store.votesRelayDisproven());
  }

  @Test
  void aVoteTheTallyAcceptedIsNeverCountedDisproven() {
    LeiosRelayStore store = store(new AtomicLong());
    DemoLeiosNotify.Vote counted = vote(2, 3, 1);
    store.putVotes(List.of(counted));
    store.voteProvenValid(counted);
    store.voteProvenInvalid(point(2), 3, counted.signature());
    assertEquals(0, store.votesRelayDisproven());
  }

  // ---- relayed too early / too late for a w49 receiver ------------------------------------------

  private static final long FROM = 100_000L; // voteFrom = onset + 3·L_hdr
  private static final long UNTIL = FROM + 4_000L + 7_000L; // + L_vote + L_diff

  @Test
  void aVoteRelayedMoreThanTheClockSkewBeforeVoteFromIsCountedTooEarly() {
    AtomicLong clock = new AtomicLong();
    LeiosRelayStore store = store(clock);
    store.noteVoteReceiveWindow(point(0), FROM, UNTIL);

    clock.set(FROM - LeiosVoteRelayTiming.MAX_CLOCK_SKEW_MILLIS - 1);
    store.putVotes(List.of(vote(0, 1, 1)));
    assertEquals(1, store.votesRelayTooEarly());

    // Within the skew, and inside the window: taken by a w49 receiver.
    clock.set(FROM - LeiosVoteRelayTiming.MAX_CLOCK_SKEW_MILLIS);
    store.putVotes(List.of(vote(0, 2, 1)));
    clock.set(FROM - 500);
    store.putVotes(List.of(vote(0, 3, 1)));
    clock.set(FROM + 3_000);
    store.putVotes(List.of(vote(0, 4, 1)));
    assertEquals(1, store.votesRelayTooEarly());
    assertEquals(0, store.votesRelayTooLate());
    assertEquals(0, store.votesRelayTimingUnknown());
  }

  @Test
  void aVoteThatIsNotRelayedIsNotCountedHoweverEarly() {
    AtomicLong clock = new AtomicLong(0);
    LeiosRelayStore store = store(clock);
    store.noteVoteReceiveWindow(point(0), FROM, UNTIL);
    store.noteVoteReceiveWindow(point(100), FROM, UNTIL);
    store.putVotes(List.of(vote(0, 1, 1))); // relayed: counted
    store.putVotes(List.of(vote(0, 1, 2))); // seat taken
    store.putVotes(List.of(vote(0, 1, 1))); // duplicate
    store.putVotes(List.of(vote(100, 1, 1))); // not votable
    assertEquals(1, store.votesRelayTooEarly());
  }

  @Test
  void ownVotesAreNotCounted() {
    AtomicLong clock = new AtomicLong(0);
    LeiosRelayStore store = store(clock);
    store.noteVoteReceiveWindow(point(0), FROM, UNTIL);
    store.putVotes(List.of(vote(0, 1, 1)), notify -> notify.run());
    assertEquals(0, store.votesRelayTooEarly());
  }

  @Test
  void aVoteRelayedMoreThanSixtySecondsAfterVoteUntilIsCountedTooLate() {
    AtomicLong clock = new AtomicLong();
    LeiosRelayStore store = store(clock);
    store.noteVoteReceiveWindow(point(0), FROM, UNTIL);
    clock.set(UNTIL + LeiosVoteRelayTiming.TOO_LATE_GRACE_MILLIS);
    store.putVotes(List.of(vote(0, 1, 1)));
    assertEquals(0, store.votesRelayTooLate(), "the last instant a w49 receiver takes");
    clock.set(UNTIL + LeiosVoteRelayTiming.TOO_LATE_GRACE_MILLIS + 1);
    store.putVotes(List.of(vote(0, 2, 1), vote(0, 3, 1)));
    assertEquals(2, store.votesRelayTooLate());
    assertEquals(0, store.votesRelayTooEarly());
  }

  @Test
  void aVoteForAnRbWithNoNotedWindowIsCountedUnknownNotInTime() {
    AtomicLong clock = new AtomicLong(0);
    LeiosRelayStore store = store(clock);
    store.noteVoteReceiveWindow(point(0), FROM, UNTIL);
    store.putVotes(List.of(vote(1, 1, 1), vote(0, 1, 1), vote(1, 2, 1)));
    assertEquals(2, store.votesRelayTimingUnknown());
    assertEquals(1, store.votesRelayTooEarly());
  }

  @Test
  void theWindowsHeldAreBounded() {
    LeiosVoteRelayTiming timing = new LeiosVoteRelayTiming();
    for (int i = 0; i < LeiosVoteRelayTiming.MAX_WINDOWS + 40; i++) {
      byte[] rb = new byte[32];
      rb[0] = (byte) i;
      rb[1] = (byte) (i >>> 8);
      timing.note(rb, FROM, UNTIL);
    }
    assertEquals(LeiosVoteRelayTiming.MAX_WINDOWS, timing.heldWindows());
    // The oldest noted RB was evicted: its votes are of unknown timing now.
    timing.count(List.of(new DemoLeiosNotify.Vote(new byte[32], 0, new byte[48])), 0L);
    assertEquals(1, timing.unknown());
    assertEquals(0, timing.tooEarly());
  }
}
