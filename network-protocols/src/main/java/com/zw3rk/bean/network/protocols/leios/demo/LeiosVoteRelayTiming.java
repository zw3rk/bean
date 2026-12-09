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

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Counts the peer votes {@link LeiosRelayStore} relays at a time an rc-2026w49 receiver refuses,
 * ending the session of the peer that sent them (count first: nothing is dropped, delayed or
 * reordered here).
 *
 * <p>rc-2026w49 ({@code checkLeiosVotes}, {@code Client/State.hs} at ouroboros-consensus {@code
 * a65b396b}) takes a vote for an announcing RB only inside {@code [voteFrom − maxClockSkew,
 * voteUntil + 60 s]}, with {@code voteFrom = onset + 3·L_hdr}, {@code voteUntil = voteFrom + L_vote
 * + L_diff}, {@code onset} the wall-clock start of the RB's slot and {@code maxClockSkew} {@code
 * defaultClockSkew} = 2 s. Before it is {@code ExnLeiosVoteTooEarly}, after it {@code
 * ExnLeiosVoteTooLate}; both disconnect the sender. Bean relays a peer's vote as it arrives, so a
 * peer that votes early makes bean the sender a w49 node drops.
 *
 * <p>The window of an RB is learnt off the forward path ({@link #note}, from the announcement
 * intake), and looked up on it lock-free: one {@link ConcurrentHashMap#get} per run of votes for
 * the same RB. A relayed vote whose RB has no noted window is counted {@link #unknown()}, so a gap
 * in the intake is visible rather than read as "in time".
 */
final class LeiosVoteRelayTiming {

  /** Upstream's {@code defaultClockSkew}: how early before {@code voteFrom} a vote is taken. */
  static final long MAX_CLOCK_SKEW_MILLIS = 2_000L;

  /** How long after {@code voteUntil} a w49 receiver still takes a vote. */
  static final long TOO_LATE_GRACE_MILLIS = 60_000L;

  /** Windows held, oldest noted first out: far more announcing RBs than votes are relayed for. */
  static final int MAX_WINDOWS = 256;

  /** An RB's w49 receive window, both ends wall-clock epoch milliseconds. */
  private record Window(long fromMillis, long untilMillis) {}

  /** RB hash to window; read lock-free on the forward path, written under {@link #order}. */
  private final ConcurrentHashMap<ByteBuffer, Window> windows = new ConcurrentHashMap<>();

  /** Noted RB hashes, oldest first, to bound {@link #windows}. Guarded by itself. */
  private final ArrayDeque<ByteBuffer> order = new ArrayDeque<>();

  private final AtomicLong tooEarly = new AtomicLong();
  private final AtomicLong tooLate = new AtomicLong();
  private final AtomicLong unknown = new AtomicLong();

  /**
   * Record the receive window of votes naming {@code rbHash}: {@code voteFromMillis = onset +
   * 3·L_hdr} and {@code voteUntilMillis = voteFrom + L_vote + L_diff}. A repeated note replaces the
   * window and keeps the RB's place in the eviction order.
   */
  void note(byte[] rbHash, long voteFromMillis, long voteUntilMillis) {
    if (rbHash == null) {
      return;
    }
    ByteBuffer key = ByteBuffer.wrap(rbHash.clone());
    Window window = new Window(voteFromMillis, voteUntilMillis);
    synchronized (order) {
      if (windows.put(key, window) == null) {
        order.addLast(key);
        while (order.size() > MAX_WINDOWS) {
          windows.remove(order.removeFirst());
        }
      }
    }
  }

  /** Count {@code relayed}, a batch of peer votes going downstream at {@code nowMillis}. */
  void count(List<DemoLeiosNotify.Vote> relayed, long nowMillis) {
    long early = 0;
    long late = 0;
    long missing = 0;
    byte[] lastHash = null;
    Window last = null;
    for (DemoLeiosNotify.Vote vote : relayed) {
      byte[] rbHash = vote.rbHash();
      if (rbHash == null) {
        missing++;
        continue;
      }
      if (lastHash == null || !Arrays.equals(lastHash, rbHash)) {
        lastHash = rbHash;
        last = windows.get(ByteBuffer.wrap(rbHash));
      }
      if (last == null) {
        missing++;
      } else if (nowMillis < last.fromMillis() - MAX_CLOCK_SKEW_MILLIS) {
        early++;
      } else if (nowMillis > last.untilMillis() + TOO_LATE_GRACE_MILLIS) {
        late++;
      }
    }
    add(tooEarly, early);
    add(tooLate, late);
    add(unknown, missing);
  }

  private static void add(AtomicLong counter, long n) {
    if (n > 0) {
      counter.addAndGet(n);
    }
  }

  /** Relayed peer votes more than {@link #MAX_CLOCK_SKEW_MILLIS} before their {@code voteFrom}. */
  long tooEarly() {
    return tooEarly.get();
  }

  /** Relayed peer votes more than {@link #TOO_LATE_GRACE_MILLIS} after their {@code voteUntil}. */
  long tooLate() {
    return tooLate.get();
  }

  /** Relayed peer votes whose RB had no noted window, so their timing was not judged. */
  long unknown() {
    return unknown.get();
  }

  /** Windows currently held (tests). */
  int heldWindows() {
    return windows.size();
  }
}
